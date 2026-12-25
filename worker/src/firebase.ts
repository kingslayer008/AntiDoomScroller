/**
 * Minimal Firebase Auth + Firestore REST + FCM client for Cloudflare Workers.
 *
 * Runs on the Workers free plan with no Cloud Functions / Blaze plan:
 *  - verifies Firebase ID tokens against Google's public JWKS (RS256),
 *  - signs service-account JWTs with WebCrypto to obtain OAuth access tokens,
 *  - implements the Firestore pieces this backend needs (point reads, transactions,
 *    merge writes, deletes, collection listing) over the Firestore REST API.
 *
 * The service-account JSON lives only in Worker secrets / local .dev.vars and is
 * never returned to clients or written to logs.
 */

export interface Env {
  FIREBASE_PROJECT_ID: string;
  /** Base64-encoded service-account JSON (single-line env var; no quoting/newline issues). */
  FIREBASE_SERVICE_ACCOUNT_BASE64: string;
}

export class ApiError extends Error {
  constructor(
    public readonly status: number,
    public readonly code: string,
    message: string,
  ) {
    super(message);
    this.name = "ApiError";
  }
}

export interface AuthUser {
  uid: string;
  email?: string;
  name?: string;
}

export interface DocSnapshot {
  path: string;
  exists: boolean;
  data: Record<string, any>;
  updateTime?: string;
}

interface ServiceAccount {
  client_email: string;
  private_key: string;
  token_uri?: string;
}

const encoder = new TextEncoder();
const decoder = new TextDecoder();

// ---------------------------------------------------------------------------------------------
// Base64url / PEM helpers
// ---------------------------------------------------------------------------------------------

function bytesToBase64(bytes: Uint8Array): string {
  let binary = "";
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    binary += String.fromCharCode(...bytes.subarray(i, i + chunk));
  }
  return btoa(binary);
}

export function base64ToBytes(value: string): Uint8Array {
  const binary = atob(value);
  const out = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i += 1) out[i] = binary.charCodeAt(i);
  return out;
}

function base64UrlEncode(bytes: Uint8Array): string {
  return bytesToBase64(bytes).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

function base64UrlEncodeString(value: string): string {
  return base64UrlEncode(encoder.encode(value));
}

function base64UrlDecodeBytes(value: string): Uint8Array {
  const padded = value.replace(/-/g, "+").replace(/_/g, "/") + "=".repeat((4 - (value.length % 4)) % 4);
  return base64ToBytes(padded);
}

function base64UrlDecodeString(value: string): string {
  return decoder.decode(base64UrlDecodeBytes(value));
}

function pemToDer(pem: string): Uint8Array {
  const body = pem
    .replace(/-----BEGIN PRIVATE KEY-----/g, "")
    .replace(/-----END PRIVATE KEY-----/g, "")
    .replace(/\s+/g, "");
  return base64ToBytes(body);
}

// ---------------------------------------------------------------------------------------------
// Service account OAuth token (cached in isolate memory)
// ---------------------------------------------------------------------------------------------

interface SigningIdentity {
  email: string;
  key: CryptoKey;
  tokenUri: string;
  scope: string;
}

let signingIdentity: SigningIdentity | null = null;
let cachedAccessToken: { accessToken: string; expiresAtMs: number } | null = null;

async function getSigningIdentity(env: Env): Promise<SigningIdentity> {
  if (signingIdentity) return signingIdentity;
  if (!env.FIREBASE_SERVICE_ACCOUNT_BASE64) {
    throw new Error("FIREBASE_SERVICE_ACCOUNT_BASE64 secret is not configured");
  }
  let raw: string;
  try {
    raw = decoder.decode(base64ToBytes(env.FIREBASE_SERVICE_ACCOUNT_BASE64.trim()));
  } catch {
    throw new Error("FIREBASE_SERVICE_ACCOUNT_BASE64 is not valid base64");
  }
  let sa: ServiceAccount;
  try {
    sa = JSON.parse(raw) as ServiceAccount;
  } catch (error) {
    console.error(
      "FIREBASE_SERVICE_ACCOUNT_BASE64 does not decode to valid JSON:",
      error instanceof Error ? error.message : "parse error",
    );
    throw new Error("FIREBASE_SERVICE_ACCOUNT_BASE64 does not decode to valid JSON");
  }
  if (!sa.client_email || !sa.private_key) {
    throw new Error("Service account is missing client_email/private_key");
  }
  const der = pemToDer(sa.private_key);
  const key = await crypto.subtle.importKey(
    "pkcs8",
    der.buffer.slice(der.byteOffset, der.byteOffset + der.byteLength) as ArrayBuffer,
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
    false,
    ["sign"],
  );
  signingIdentity = {
    email: sa.client_email,
    key,
    tokenUri: sa.token_uri || "https://oauth2.googleapis.com/token",
    scope: [
      "https://www.googleapis.com/auth/datastore",
      "https://www.googleapis.com/auth/firebase.messaging",
    ].join(" "),
  };
  return signingIdentity;
}

async function signJwt(identity: SigningIdentity): Promise<string> {
  const now = Math.floor(Date.now() / 1000);
  const header = base64UrlEncodeString(JSON.stringify({ alg: "RS256", typ: "JWT" }));
  const payload = base64UrlEncodeString(
    JSON.stringify({
      iss: identity.email,
      scope: identity.scope,
      aud: identity.tokenUri,
      iat: now,
      exp: now + 3600,
    }),
  );
  const signingInput = `${header}.${payload}`;
  const signature = await crypto.subtle.sign(
    "RSASSA-PKCS1-v1_5",
    identity.key,
    encoder.encode(signingInput),
  );
  return `${signingInput}.${base64UrlEncode(new Uint8Array(signature))}`;
}

export async function getGoogleAccessToken(env: Env, forceRefresh = false): Promise<string> {
  const identity = await getSigningIdentity(env);
  if (!forceRefresh && cachedAccessToken && cachedAccessToken.expiresAtMs > Date.now() + 60_000) {
    return cachedAccessToken.accessToken;
  }
  const assertion = await signJwt(identity);
  const body = new URLSearchParams({
    grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
    assertion,
  });
  const res = await fetch(identity.tokenUri, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body,
  });
  const json = (await res.json().catch(() => ({}))) as Record<string, any>;
  if (!res.ok || typeof json.access_token !== "string") {
    throw new Error(
      `Google OAuth token exchange failed (${res.status}): ${String(json.error_description || json.error || "unknown")}`,
    );
  }
  const expiresInSec = Number(json.expires_in ?? 3600);
  cachedAccessToken = {
    accessToken: json.access_token,
    expiresAtMs: Date.now() + Math.max(60, expiresInSec - 120) * 1000,
  };
  return json.access_token;
}

// ---------------------------------------------------------------------------------------------
// Firebase ID token verification (Google secure token JWKS)
// ---------------------------------------------------------------------------------------------

const FIREBASE_JWKS_URL =
  "https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com";

interface JwksCache {
  keys: Map<string, JsonWebKey>;
  fetchedAtMs: number;
}

let jwksCache: JwksCache | null = null;
let signingKeyCache = new Map<string, CryptoKey>();

async function refreshJwks(): Promise<JwksCache> {
  const res = await fetch(FIREBASE_JWKS_URL, { headers: { Accept: "application/json" } });
  if (!res.ok) throw new Error(`Could not fetch Google secure-token JWKS (${res.status})`);
  const json = (await res.json()) as { keys?: Array<JsonWebKey & { kid?: string }> };
  const keys = new Map<string, JsonWebKey>();
  for (const key of json.keys || []) {
    if (key.kid) keys.set(key.kid, key);
  }
  if (keys.size === 0) throw new Error("Google secure-token JWKS contained no keys");
  jwksCache = { keys, fetchedAtMs: Date.now() };
  signingKeyCache = new Map();
  return jwksCache;
}

async function verifyJwtWithJwks(token: string): Promise<Record<string, any>> {
  const parts = token.split(".");
  if (parts.length !== 3) throw new ApiError(401, "UNAUTHENTICATED", "Sign in first.");
  let header: Record<string, any>;
  try {
    header = JSON.parse(base64UrlDecodeString(parts[0]));
  } catch {
    throw new ApiError(401, "UNAUTHENTICATED", "Sign in first.");
  }
  if (header.alg !== "RS256" || typeof header.kid !== "string") {
    throw new ApiError(401, "UNAUTHENTICATED", "Sign in first.");
  }

  let cache = jwksCache && Date.now() - jwksCache.fetchedAtMs < 60 * 60 * 1000 ? jwksCache : await refreshJwks();
  let jwk = cache.keys.get(header.kid);
  if (!jwk) {
    cache = await refreshJwks();
    jwk = cache.keys.get(header.kid);
  }
  if (!jwk) throw new ApiError(401, "UNAUTHENTICATED", "Sign in first.");

  let cryptoKey = signingKeyCache.get(header.kid);
  if (!cryptoKey) {
    cryptoKey = await crypto.subtle.importKey(
      "jwk",
      jwk,
      { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
      false,
      ["verify"],
    );
    signingKeyCache.set(header.kid, cryptoKey);
  }

  let signatureValid = false;
  try {
    signatureValid = await crypto.subtle.verify(
      "RSASSA-PKCS1-v1_5",
      cryptoKey,
      base64UrlDecodeBytes(parts[2]).buffer as ArrayBuffer,
      encoder.encode(`${parts[0]}.${parts[1]}`),
    );
  } catch {
    signatureValid = false;
  }
  if (!signatureValid) throw new ApiError(401, "UNAUTHENTICATED", "Sign in first.");

  let payload: Record<string, any>;
  try {
    payload = JSON.parse(base64UrlDecodeString(parts[1]));
  } catch {
    throw new ApiError(401, "UNAUTHENTICATED", "Sign in first.");
  }
  return payload;
}

export async function verifyFirebaseIdToken(env: Env, idToken: string): Promise<AuthUser> {
  const payload = await verifyJwtWithJwks(idToken);
  const projectId = env.FIREBASE_PROJECT_ID;
  const nowSeconds = Math.floor(Date.now() / 1000);
  const valid =
    payload.aud === projectId &&
    payload.iss === `https://securetoken.google.com/${projectId}` &&
    typeof payload.sub === "string" &&
    payload.sub.length > 0 &&
    typeof payload.exp === "number" &&
    payload.exp > nowSeconds &&
    typeof payload.iat === "number" &&
    payload.iat <= nowSeconds + 60;
  if (!valid) throw new ApiError(401, "UNAUTHENTICATED", "Sign in first.");
  return {
    uid: payload.sub,
    email: typeof payload.email === "string" ? payload.email : undefined,
    name: typeof payload.name === "string" ? payload.name : undefined,
  };
}

// ---------------------------------------------------------------------------------------------
// Firestore REST value codec
// ---------------------------------------------------------------------------------------------

type FsValue = Record<string, any>;

function encodeValue(value: unknown): FsValue {
  if (value === null) return { nullValue: null };
  if (typeof value === "string") return { stringValue: value };
  if (typeof value === "boolean") return { booleanValue: value };
  if (typeof value === "number") {
    if (!Number.isFinite(value)) throw new Error("Cannot encode non-finite number in Firestore");
    if (Number.isInteger(value)) return { integerValue: String(value) };
    return { doubleValue: value };
  }
  if (Array.isArray(value)) {
    return { arrayValue: { values: value.filter((v) => v !== undefined).map(encodeValue) } };
  }
  if (typeof value === "object") {
    return { mapValue: { fields: encodeFields(value as Record<string, unknown>) } };
  }
  throw new Error(`Unsupported Firestore value type: ${typeof value}`);
}

function encodeFields(data: Record<string, unknown>): Record<string, FsValue> {
  const fields: Record<string, FsValue> = {};
  for (const [key, value] of Object.entries(data)) {
    if (value === undefined) continue;
    fields[key] = encodeValue(value);
  }
  return fields;
}

function decodeValue(value: FsValue | undefined): any {
  if (!value) return null;
  if ("nullValue" in value) return null;
  if ("stringValue" in value) return value.stringValue;
  if ("booleanValue" in value) return Boolean(value.booleanValue);
  if ("integerValue" in value) return Number(value.integerValue);
  if ("doubleValue" in value) return Number(value.doubleValue);
  if ("timestampValue" in value) return value.timestampValue;
  if ("arrayValue" in value) return (value.arrayValue?.values || []).map((v: FsValue) => decodeValue(v));
  if ("mapValue" in value) return decodeFields(value.mapValue?.fields || {});
  return null;
}

function decodeFields(fields: Record<string, FsValue> | undefined): Record<string, any> {
  const out: Record<string, any> = {};
  for (const [key, value] of Object.entries(fields || {})) out[key] = decodeValue(value);
  return out;
}

// ---------------------------------------------------------------------------------------------
// Firestore REST transport
// ---------------------------------------------------------------------------------------------

class FirestoreHttpError extends Error {
  constructor(
    public readonly httpStatus: number,
    public readonly status: string,
    message: string,
  ) {
    super(message);
    this.name = "FirestoreHttpError";
  }
}

function firestoreBase(env: Env): string {
  return `https://firestore.googleapis.com/v1/projects/${env.FIREBASE_PROJECT_ID}/databases/(default)`;
}

function encodeDocPath(path: string): string {
  return path
    .split("/")
    .filter(Boolean)
    .map((segment) => encodeURIComponent(segment))
    .join("/");
}

export function resourceName(env: Env, path: string): string {
  return `projects/${env.FIREBASE_PROJECT_ID}/databases/(default)/documents/${encodeDocPath(path)}`;
}

export function docName(env: Env, path: string): string {
  return `${firestoreBase(env)}/documents/${encodeDocPath(path)}`;
}

async function fsFetch(env: Env, url: string, init: RequestInit = {}, allowRetry = true): Promise<Response> {
  const accessToken = await getGoogleAccessToken(env);
  const headers = new Headers(init.headers || {});
  headers.set("Authorization", `Bearer ${accessToken}`);
  if (init.body && !headers.has("Content-Type")) headers.set("Content-Type", "application/json");
  const res = await fetch(url, { ...init, headers });
  if (res.status === 401 && allowRetry) {
    cachedAccessToken = null;
    return fsFetch(env, url, init, false);
  }
  return res;
}

async function throwFirestoreError(res: Response): Promise<never> {
  let status = "UNKNOWN";
  let message = `Firestore request failed with HTTP ${res.status}`;
  try {
    const body = (await res.json()) as { error?: { status?: string; message?: string } };
    if (body.error?.status) status = body.error.status;
    if (body.error?.message) message = body.error.message;
  } catch {
    // keep defaults
  }
  throw new FirestoreHttpError(res.status, status, message);
}

function parseDocument(path: string, doc: any): DocSnapshot {
  return {
    path,
    exists: true,
    data: decodeFields(doc.fields),
    updateTime: typeof doc.updateTime === "string" ? doc.updateTime : undefined,
  };
}

export async function getDoc(
  env: Env,
  path: string,
  transactionId?: string,
): Promise<DocSnapshot> {
  const url = transactionId
    ? `${docName(env, path)}?transaction=${encodeURIComponent(transactionId)}`
    : docName(env, path);
  const res = await fsFetch(env, url);
  if (res.status === 404) return { path, exists: false, data: {} };
  if (!res.ok) await throwFirestoreError(res);
  return parseDocument(path, await res.json());
}

export async function listDocs(env: Env, collectionPath: string): Promise<Array<{ id: string; data: Record<string, any> }>> {
  const res = await fsFetch(env, `${docName(env, collectionPath)}?pageSize=100`);
  if (res.status === 404) return [];
  if (!res.ok) await throwFirestoreError(res);
  const json = (await res.json()) as { documents?: any[] };
  return (json.documents || []).map((doc: any) => {
    const segments = String(doc.name || "").split("/");
    return {
      id: decodeURIComponent(segments[segments.length - 1] || ""),
      data: decodeFields(doc.fields),
    };
  });
}

interface Precondition {
  exists?: boolean;
  updateTime?: string;
}

function preconditionFor(snapshot: DocSnapshot): Precondition {
  return snapshot.exists && snapshot.updateTime
    ? { updateTime: snapshot.updateTime }
    : { exists: false };
}

function updateWrite(env: Env, path: string, data: Record<string, unknown>, mergeFields?: string[], precondition?: Precondition) {
  const write: Record<string, any> = {
    update: { name: resourceName(env, path), fields: encodeFields(data) },
  };
  if (mergeFields) write.updateMask = { fieldPaths: mergeFields };
  if (precondition) write.currentDocument = precondition;
  return write;
}

function deleteWrite(env: Env, path: string, precondition?: Precondition) {
  const write: Record<string, any> = { delete: resourceName(env, path) };
  if (precondition) write.currentDocument = precondition;
  return write;
}

async function commitWrites(env: Env, writes: any[], transactionId?: string): Promise<void> {
  if (writes.length === 0) return;
  const res = await fsFetch(env, `${firestoreBase(env)}/documents:commit`, {
    method: "POST",
    body: JSON.stringify({ ...(transactionId ? { transaction: transactionId } : {}), writes }),
  });
  if (!res.ok) await throwFirestoreError(res);
}

/** Merge-update a document outside a transaction. */
export async function mergeDoc(
  env: Env,
  path: string,
  patch: Record<string, unknown>,
  mustExist = false,
): Promise<void> {
  const fieldPaths = Object.keys(patch).filter((key) => patch[key] !== undefined);
  await commitWrites(env, [
    updateWrite(env, path, patch, fieldPaths, mustExist ? { exists: true } : undefined),
  ]);
}

/** Overwrite a document outside a transaction. */
export async function overwriteDoc(env: Env, path: string, data: Record<string, unknown>): Promise<void> {
  await commitWrites(env, [updateWrite(env, path, data)]);
}

/** Delete a document (used by tests/cleanup and token cleanup). */
export async function deleteDoc(env: Env, path: string): Promise<void> {
  await commitWrites(env, [deleteWrite(env, path)]);
}

function isConflict(error: unknown): boolean {
  return (
    error instanceof FirestoreHttpError &&
    (error.httpStatus === 409 ||
      error.status === "ABORTED" ||
      (error.httpStatus === 400 &&
        /transaction|concurrent|precondition|contention|try again/i.test(error.message)))
  );
}

function delay(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

interface TransactionRead {
  exists: boolean;
  updateTime?: string;
}

/** Firestore REST transaction with optimistic-concurrency retry. */
export class FsTransaction {
  private writes: any[] = [];
  private reads = new Map<string, TransactionRead>();
  private closed = false;

  constructor(
    private readonly env: Env,
    private readonly transactionId: string,
  ) {}

  async get(path: string): Promise<DocSnapshot> {
    const snapshot = await getDoc(this.env, path, this.transactionId);
    this.reads.set(path, { exists: snapshot.exists, updateTime: snapshot.updateTime });
    return snapshot;
  }

  private precondition(path: string): Precondition | undefined {
    const read = this.reads.get(path);
    if (!read) return undefined;
    return read.exists && read.updateTime ? { updateTime: read.updateTime } : { exists: false };
  }

  /** Replace the whole document (or create it). */
  set(path: string, data: Record<string, unknown>): void {
    this.writes.push(updateWrite(this.env, path, data, undefined, this.precondition(path)));
  }

  /** Merge only the provided top-level fields. */
  update(path: string, patch: Record<string, unknown>, mustExist = false): void {
    const fieldPaths = Object.keys(patch).filter((key) => patch[key] !== undefined);
    let precondition = this.precondition(path);
    if (!precondition && mustExist) precondition = { exists: true };
    this.writes.push(updateWrite(this.env, path, patch, fieldPaths, precondition));
  }

  delete(path: string): void {
    // Deletes are idempotent in the Firestore SDK; only use a precondition when we actually
    // read an existing document in this transaction. An unread or missing document must not
    // fail the commit with "No document to update".
    const read = this.reads.get(path);
    const precondition = read && read.exists && read.updateTime ? { updateTime: read.updateTime } : undefined;
    this.writes.push(deleteWrite(this.env, path, precondition));
  }

  async commit(): Promise<void> {
    if (this.closed) throw new Error("Transaction already finished");
    this.closed = true;
    await commitWrites(this.env, this.writes, this.transactionId);
  }

  async rollback(): Promise<void> {
    if (this.closed) return;
    this.closed = true;
    await fsFetch(this.env, `${firestoreBase(this.env)}/documents:rollback`, {
      method: "POST",
      body: JSON.stringify({ transaction: this.transactionId }),
    }).catch(() => undefined);
  }
}

export async function runTransaction<T>(env: Env, callback: (tx: FsTransaction) => Promise<T>): Promise<T> {
  let lastError: unknown;
  for (let attempt = 0; attempt < 6; attempt += 1) {
    const beginRes = await fsFetch(env, `${firestoreBase(env)}/documents:beginTransaction`, {
      method: "POST",
      body: JSON.stringify({ options: { readWrite: {} } }),
    });
    if (!beginRes.ok) await throwFirestoreError(beginRes);
    const beginJson = (await beginRes.json()) as { transaction?: string };
    if (!beginJson.transaction) throw new Error("Firestore did not return a transaction id");
    const tx = new FsTransaction(env, beginJson.transaction);
    try {
      const result = await callback(tx);
      await tx.commit();
      return result;
    } catch (error) {
      await tx.rollback();
      lastError = error;
      if (isConflict(error) && attempt < 5) {
        await delay(60 * 2 ** attempt + Math.floor(Math.random() * 60));
        continue;
      }
      throw error;
    }
  }
  throw lastError ?? new Error("Transaction failed after retries");
}

// ---------------------------------------------------------------------------------------------
// IDs / random helpers
// ---------------------------------------------------------------------------------------------

const ID_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

export function randomId(length = 20): string {
  const bytes = new Uint8Array(length);
  crypto.getRandomValues(bytes);
  let out = "";
  for (const byte of bytes) out += ID_ALPHABET[byte % ID_ALPHABET.length];
  return out;
}

export function randomDigits(count: number): string {
  let out = "";
  const limit = Math.floor(256 / 10) * 10;
  while (out.length < count) {
    const bytes = new Uint8Array(1);
    crypto.getRandomValues(bytes);
    if (bytes[0] < limit) out += String(bytes[0] % 10);
  }
  return out;
}

export async function sha256HmacBase64(secret: Uint8Array, message: string): Promise<string> {
  const key = await crypto.subtle.importKey(
    "raw",
    secret.buffer.slice(secret.byteOffset, secret.byteOffset + secret.byteLength) as ArrayBuffer,
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"],
  );
  const signature = await crypto.subtle.sign("HMAC", key, encoder.encode(message));
  return bytesToBase64(new Uint8Array(signature));
}

export function timingSafeEqualBase64(a: string, b: string): boolean {
  let left: Uint8Array;
  let right: Uint8Array;
  try {
    left = base64ToBytes(a);
    right = base64ToBytes(b);
  } catch {
    return false;
  }
  if (left.length !== right.length) return false;
  let diff = 0;
  for (let i = 0; i < left.length; i += 1) diff |= left[i] ^ right[i];
  return diff === 0;
}

export async function randomBase64(bytes = 32): Promise<string> {
  const buffer = new Uint8Array(bytes);
  crypto.getRandomValues(buffer);
  return bytesToBase64(buffer);
}
