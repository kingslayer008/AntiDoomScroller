/**
 * AntiDoomscroller backend — Cloudflare Worker edition.
 *
 * This is the same server-authoritative logic as functions/src/index.ts, ported to
 * Firestore REST + WebCrypto so it runs on the Cloudflare Workers free plan without
 * Firebase Blaze billing. No Firebase config / API key / service account is stored
 * in the repository; the service-account JSON is a Worker secret.
 */
import {
  ApiError,
  base64ToBytes,
  deleteDoc,
  getDoc,
  getGoogleAccessToken,
  listDocs,
  mergeDoc,
  randomBase64,
  randomDigits,
  randomId,
  runTransaction,
  sha256HmacBase64,
  timingSafeEqualBase64,
  verifyFirebaseIdToken,
  type AuthUser,
  type Env,
  type FsTransaction,
} from "./firebase";

const CODE_TTL_MS = 5 * 60 * 1000;
const REQUEST_TTL_MS = 2 * 60 * 60 * 1000;
const INVITE_TTL_MS = 24 * 60 * 60 * 1000;
const MAX_CODE_ATTEMPTS = 5;
const USER_FAIL_WINDOW_MS = 15 * 60 * 1000;
const USER_FAIL_LIMIT = 12;
const ALLOWED_GRANTS = new Set([5, 15, 30, 60, -1]);
const INVITE_FAIL_LIMIT = 10;
const INVITE_FAIL_WINDOW_MS = 15 * 60 * 1000;
const MAX_BODY_BYTES = 64 * 1024;
const REQUESTS_PER_MINUTE = 120;
const MAX_DAILY_MINUTES = 1440;
const PACKAGE_RE = /^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$/;
const INVITE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

type Role = "focus" | "partner";
type RequestStatus = "PENDING" | "CODE_ISSUED" | "REDEEMED" | "DENIED" | "CANCELLED";

const invalid = (message: string) => new ApiError(400, "INVALID_ARGUMENT", message);
const unauthenticated = (message = "Sign in first.") => new ApiError(401, "UNAUTHENTICATED", message);
const forbidden = (message: string) => new ApiError(403, "PERMISSION_DENIED", message);
const notFound = (message: string) => new ApiError(404, "NOT_FOUND", message);
const conflict = (message: string) => new ApiError(409, "FAILED_PRECONDITION", message);
const exhausted = (message: string) => new ApiError(429, "RESOURCE_EXHAUSTED", message);
const expired = (message: string) => new ApiError(410, "DEADLINE_EXCEEDED", message);

// ---------------------------------------------------------------------------------------------
// Validation and formatting helpers
// ---------------------------------------------------------------------------------------------

function asRecord(value: unknown): Record<string, any> {
  if (value === null || typeof value !== "object" || Array.isArray(value)) return {};
  return value as Record<string, any>;
}

function requiredText(value: unknown, field: string, maxLength: number): string {
  if (typeof value !== "string") throw invalid(`${field} is required.`);
  const clean = value.trim();
  if (!clean) throw invalid(`${field} is required.`);
  if (clean.length > maxLength) throw invalid(`${field} must be at most ${maxLength} characters.`);
  return clean;
}

function optionalText(value: unknown, maxLength: number): string {
  if (value === null || value === undefined || typeof value !== "string") return "";
  return value.trim().slice(0, maxLength);
}

function wholeNumber(value: unknown, field: string, min: number, max: number): number {
  if (typeof value !== "number" || !Number.isInteger(value) || value < min || value > max) {
    throw invalid(`${field} must be a whole number between ${min} and ${max}.`);
  }
  return value;
}

function appPackage(value: unknown): string {
  const pkg = requiredText(value, "App package", 200);
  if (!PACKAGE_RE.test(pkg)) throw invalid("That app package name doesn't look valid.");
  return pkg;
}

function validTimezone(value: unknown): string {
  const tz = requiredText(value, "Timezone", 64);
  try {
    new Intl.DateTimeFormat("en-US", { timeZone: tz }).format(new Date());
    return tz;
  } catch {
    throw invalid("Unknown timezone.");
  }
}

function validGrant(value: unknown, field = "Time option"): number {
  const minutes = wholeNumber(value, field, -1, 1440);
  if (!ALLOWED_GRANTS.has(minutes)) {
    throw invalid("Choose 5, 15, 30, 60 minutes, or the rest of today.");
  }
  return minutes;
}

function validRole(value: unknown): Role {
  if (value === "focus" || value === "partner") return value;
  throw invalid("Choose whether you are the focus user or the partner.");
}

function dayKeyFor(nowMs: number, timeZone: string): string {
  const parts = new Intl.DateTimeFormat("en-US", {
    timeZone,
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
  }).formatToParts(new Date(nowMs));
  const get = (type: string) => parts.find((part) => part.type === type)?.value ?? "";
  return `${get("year")}-${get("month")}-${get("day")}`;
}

function grantLabel(minutes: number): string {
  return minutes === -1 ? "the rest of today" : `${minutes} minutes`;
}

function generateInviteCode(): string {
  // 8 chars from a 32-symbol alphabet = 40 bits of entropy. 6-char legacy codes remain
  // accepted by joinHousehold until they expire, but every newly issued code is 8 chars.
  const bytes = new Uint8Array(8);
  crypto.getRandomValues(bytes);
  let result = "";
  for (const byte of bytes) result += INVITE_ALPHABET[byte % INVITE_ALPHABET.length];
  return result;
}

// ---------------------------------------------------------------------------------------------
// Shared Firestore helpers
// ---------------------------------------------------------------------------------------------

function isHouseholdMember(household: Record<string, any>, uid: string): boolean {
  return Array.isArray(household.memberUids) && household.memberUids.includes(uid);
}

async function requireHousehold(env: Env, householdId: unknown, uid: string): Promise<Record<string, any>> {
  const hid = requiredText(householdId, "Household", 128);
  const snap = await getDoc(env, `households/${hid}`);
  if (!snap.exists) throw notFound("That household no longer exists.");
  if (!isHouseholdMember(snap.data, uid)) throw forbidden("You are not part of this household.");
  return { ...snap.data, id: hid };
}

function requireRole(household: Record<string, any>, uid: string, role: Role): void {
  const actual = household.focusUid === uid ? "focus" : household.partnerUid === uid ? "partner" : null;
  if (actual !== role) {
    throw forbidden(
      role === "partner"
        ? "Only the accountability partner can do that."
        : "Only the focus user can do that.",
    );
  }
}

// --- Invite-guess throttle (per Firebase account, 10 failures / 15 min) --------------------
async function assertInviteAttemptAllowed(env: Env, uid: string): Promise<void> {
  const snap = await getDoc(env, `_rateLimits/invite_${uid}`);
  const now = Date.now();
  if (!snap.exists) return;
  const windowStart = Number(snap.data.windowStart ?? 0);
  const failures = Number(snap.data.failures ?? 0);
  if (windowStart > 0 && now - windowStart < INVITE_FAIL_WINDOW_MS && failures >= INVITE_FAIL_LIMIT) {
    throw exhausted("Too many invalid invite attempts. Try again in a few minutes.");
  }
}

async function recordInviteFailure(env: Env, uid: string): Promise<void> {
  const path = `_rateLimits/invite_${uid}`;
  await runTransaction(env, async (tx) => {
    const snap = await tx.get(path);
    const now = Date.now();
    const windowStart = Number(snap.exists ? snap.data.windowStart ?? 0 : 0);
    const inWindow = windowStart > 0 && now - windowStart < INVITE_FAIL_WINDOW_MS;
    const failures = inWindow ? Number(snap.data.failures ?? 0) : 0;
    tx.update(path, {
      windowStart: inWindow ? windowStart : now,
      failures: failures + 1,
      updatedAt: now,
    });
  });
}

const householdRef = (hid: string) => `households/${hid}`;

let cachedPepper: Uint8Array | null = null;

/** HMAC pepper lives in server-only Firestore `_server/config` (rules deny all clients). */
async function getPepper(env: Env): Promise<Uint8Array> {
  if (cachedPepper) return cachedPepper;
  const encoded = await runTransaction(env, async (tx) => {
    const snap = await tx.get("_server/config");
    const existing = snap.exists ? snap.data.codePepper : null;
    if (typeof existing === "string" && existing.length >= 32) return existing as string;
    const created = await randomBase64(32);
    tx.update("_server/config", { codePepper: created, createdAt: Date.now() });
    return created;
  });
  cachedPepper = base64ToBytes(encoded);
  return cachedPepper;
}

async function hashCode(env: Env, householdId: string, requestId: string, code: string): Promise<string> {
  const pepper = await getPepper(env);
  return sha256HmacBase64(pepper, `${householdId}:${requestId}:${code}`);
}

interface PushPayload {
  type: string;
  title: string;
  body: string;
}

/** Data-only FCM notification; never contains an unlock code. */
async function sendPushToRole(env: Env, householdId: string, targetRole: Role, data: PushPayload): Promise<void> {
  try {
    const docs = await listDocs(env, `households/${householdId}/privateTokens`);
    const tokens = docs
      .filter((doc) => doc.data.role === targetRole && typeof doc.data.token === "string" && doc.data.token.length > 10)
      .slice(0, 20);
    if (tokens.length === 0) return;
    const accessToken = await getGoogleAccessToken(env);
    for (const tokenDoc of tokens) {
      const res = await fetch(
        `https://fcm.googleapis.com/v1/projects/${env.FIREBASE_PROJECT_ID}/messages:send`,
        {
          method: "POST",
          headers: {
            Authorization: `Bearer ${accessToken}`,
            "Content-Type": "application/json",
          },
          body: JSON.stringify({
            message: {
              token: tokenDoc.data.token,
              data: { type: data.type, title: data.title, body: data.body },
              android: { priority: "high" },
            },
          }),
        },
      );
      if (!res.ok) {
        let errorCode = "";
        try {
          const errorJson = (await res.json()) as any;
          errorCode = String(errorJson?.error?.details?.[0]?.errorCode || errorJson?.error?.status || "");
        } catch {
          // ignore parse errors
        }
        if (res.status === 404 || errorCode === "UNREGISTERED") {
          await deleteDoc(env, `households/${householdId}/privateTokens/${tokenDoc.id}`);
        }
      }
    }
  } catch (error) {
    // Push failure must never fail the unlock transaction.
    console.warn("push delivery failed:", error instanceof Error ? error.message : "unknown error");
  }
}

// ---------------------------------------------------------------------------------------------
// Household setup
// ---------------------------------------------------------------------------------------------

async function createHousehold(env: Env, user: AuthUser, data: Record<string, any>): Promise<Record<string, any>> {
  const uid = user.uid;
  const role = validRole(data.role);
  const displayName = requiredText(data.displayName, "Name", 50);
  const timezone = validTimezone(data.timezone);
  const now = Date.now();
  const expiresAt = now + INVITE_TTL_MS;
  const householdId = randomId(20);
  const indexRef = `_userHouseholds/${uid}`;
  let inviteCode = "";

  await runTransaction(env, async (tx) => {
    const indexSnap = await tx.get(indexRef);
    if (indexSnap.exists) throw conflict("You are already part of a household.");

    for (let attempt = 0; attempt < 6 && !inviteCode; attempt += 1) {
      const candidate = generateInviteCode();
      const inviteSnap = await tx.get(`inviteCodes/${candidate}`);
      if (!inviteSnap.exists) inviteCode = candidate;
    }
    if (!inviteCode) throw new ApiError(409, "ABORTED", "Could not allocate an invite code. Please try again.");

    tx.set(householdRef(householdId), {
      name: `${displayName}'s household`,
      focusUid: role === "focus" ? uid : null,
      partnerUid: role === "partner" ? uid : null,
      focusName: role === "focus" ? displayName : "",
      partnerName: role === "partner" ? displayName : "",
      memberUids: [uid],
      timezone,
      inviteCode,
      inviteExpiresAt: expiresAt,
      policyVersion: 1,
      createdAt: now,
      updatedAt: now,
    });
    tx.set(`inviteCodes/${inviteCode}`, {
      householdId,
      createdBy: uid,
      createdAt: now,
      expiresAt,
    });
    tx.set(indexRef, { householdId, role, joinedAt: now });
  });

  return { householdId, inviteCode, expiresAt, role, timezone, serverTime: now };
}

async function joinHousehold(env: Env, user: AuthUser, data: Record<string, any>): Promise<Record<string, any>> {
  const uid = user.uid;
  const displayName = requiredText(data.displayName, "Name", 50);
  const code = requiredText(data.inviteCode, "Invite code", 16).toUpperCase();
  if (!/^[A-Z0-9]{4,10}$/.test(code)) throw invalid("That invite code doesn't look valid.");
  const now = Date.now();
  const indexRef = `_userHouseholds/${uid}`;
  let householdId = "";
  let joinedRole: Role = "focus";

  await assertInviteAttemptAllowed(env, uid);
  try {
    await runTransaction(env, async (tx) => {
      const inviteSnap = await tx.get(`inviteCodes/${code}`);
    if (!inviteSnap.exists) {
      throw invalid("That invite code isn't valid. Ask your partner for a new one.");
    }
    const hid = String(inviteSnap.data.householdId || "");
    if (!hid) throw invalid("That invite code isn't valid.");
    const hSnap = await tx.get(householdRef(hid));
    const indexSnap = await tx.get(indexRef);

    if (indexSnap.exists) throw conflict("You are already part of a household.");
    if (!hSnap.exists) throw notFound("That household no longer exists.");
    const h = hSnap.data;
    if (h.focusUid === uid || h.partnerUid === uid) throw conflict("You are already part of this household.");
    if (h.focusUid && h.partnerUid) throw conflict("That household already has two people.");
    const expiry = Number(inviteSnap.data.expiresAt ?? h.inviteExpiresAt ?? 0);
    if (expiry > 0 && expiry <= now) throw expired("That invite code has expired. Ask for a fresh one.");
    if (h.inviteCode && h.inviteCode !== code) throw invalid("That invite code was replaced. Ask for the latest one.");

    const updates: Record<string, any> = {
      memberUids: [...(Array.isArray(h.memberUids) ? h.memberUids : []), uid],
      inviteCode: null,
      inviteExpiresAt: null,
      policyVersion: Number(h.policyVersion ?? 1) + 1,
      updatedAt: now,
    };
    if (!h.focusUid) {
      joinedRole = "focus";
      updates.focusUid = uid;
      updates.focusName = displayName;
    } else {
      joinedRole = "partner";
      updates.partnerUid = uid;
      updates.partnerName = displayName;
    }
      tx.update(householdRef(hid), updates);
      tx.delete(`inviteCodes/${code}`);
      tx.set(indexRef, { householdId: hid, role: joinedRole, joinedAt: now });
      householdId = hid;
    });
  } catch (error) {
    // Count failed invite attempts per account so invite codes cannot be brute-forced.
    if (error instanceof ApiError && [400, 404, 409, 410].includes(error.status)) {
      await recordInviteFailure(env, uid).catch(() => undefined);
    }
    throw error;
  }

  await deleteDoc(env, `_rateLimits/invite_${uid}`).catch(() => undefined);
  return { householdId, role: joinedRole, serverTime: now };
}

async function rotateInvite(env: Env, user: AuthUser, data: Record<string, any>): Promise<Record<string, any>> {
  const uid = user.uid;
  const hid = requiredText(data.householdId, "Household", 128);
  const now = Date.now();
  const expiresAt = now + INVITE_TTL_MS;
  let newCode = "";

  await runTransaction(env, async (tx) => {
    const hSnap = await tx.get(householdRef(hid));
    if (!hSnap.exists) throw notFound("That household no longer exists.");
    const h = hSnap.data;
    if (!isHouseholdMember(h, uid)) throw forbidden("You are not part of this household.");
    if (h.focusUid && h.partnerUid) throw conflict("Both people have already joined. No invite is needed.");
    const oldCode = typeof h.inviteCode === "string" && h.inviteCode ? h.inviteCode : null;
    if (oldCode) await tx.get(`inviteCodes/${oldCode}`);
    for (let attempt = 0; attempt < 6 && !newCode; attempt += 1) {
      const candidate = generateInviteCode();
      if (candidate === oldCode) continue;
      const candidateSnap = await tx.get(`inviteCodes/${candidate}`);
      if (!candidateSnap.exists) newCode = candidate;
    }
    if (!newCode) throw new ApiError(409, "ABORTED", "Could not allocate an invite code. Please try again.");
    if (oldCode) tx.delete(`inviteCodes/${oldCode}`);
    tx.set(`inviteCodes/${newCode}`, { householdId: hid, createdBy: uid, createdAt: now, expiresAt });
    tx.update(householdRef(hid), { inviteCode: newCode, inviteExpiresAt: expiresAt, updatedAt: now });
  });

  return { inviteCode: newCode, expiresAt, serverTime: now };
}

// ---------------------------------------------------------------------------------------------
// Limits: focus proposes, partner controls active caps
// ---------------------------------------------------------------------------------------------

async function proposeApp(env: Env, user: AuthUser, data: Record<string, any>): Promise<Record<string, any>> {
  const uid = user.uid;
  const hid = requiredText(data.householdId, "Household", 128);
  const packageName = appPackage(data.packageName);
  const appLabel = requiredText(data.appLabel, "App name", 80);
  const proposedMinutes = wholeNumber(data.proposedMinutes ?? 60, "Proposed minutes", 1, MAX_DAILY_MINUTES);
  const now = Date.now();
  const limitPath = `households/${hid}/limits/${packageName}`;

  await runTransaction(env, async (tx) => {
    const hSnap = await tx.get(householdRef(hid));
    if (!hSnap.exists) throw notFound("That household no longer exists.");
    const h = hSnap.data;
    requireRole({ ...h, id: hid }, uid, "focus");
    const limitSnap = await tx.get(limitPath);
    const existing = limitSnap.exists ? limitSnap.data : null;
    if (existing && Number(existing.dailyLimitMinutes ?? 0) > 0) {
      tx.update(limitPath, { appLabel, updatedAt: now });
    } else {
      tx.update(limitPath, {
        packageName,
        appLabel,
        dailyLimitMinutes: 0,
        proposedMinutes,
        active: false,
        proposedBy: uid,
        proposedAt: existing?.proposedAt ?? now,
        updatedAt: now,
      });
    }
    tx.update(householdRef(hid), { policyVersion: Number(h.policyVersion ?? 1) + 1, updatedAt: now });
  });

  return { ok: true, serverTime: now };
}

async function removeProposedApp(env: Env, user: AuthUser, data: Record<string, any>): Promise<Record<string, any>> {
  const uid = user.uid;
  const hid = requiredText(data.householdId, "Household", 128);
  const packageName = appPackage(data.packageName);
  const now = Date.now();
  const limitPath = `households/${hid}/limits/${packageName}`;

  await runTransaction(env, async (tx) => {
    const hSnap = await tx.get(householdRef(hid));
    if (!hSnap.exists) throw notFound("That household no longer exists.");
    const h = hSnap.data;
    requireRole({ ...h, id: hid }, uid, "focus");
    const limitSnap = await tx.get(limitPath);
    if (!limitSnap.exists) return;
    if (Number(limitSnap.data.dailyLimitMinutes ?? 0) > 0) {
      throw forbidden("Only your partner can remove an active limit.");
    }
    tx.delete(limitPath);
    tx.update(householdRef(hid), { policyVersion: Number(h.policyVersion ?? 1) + 1, updatedAt: now });
  });

  return { ok: true, serverTime: now };
}

async function setLimit(env: Env, user: AuthUser, data: Record<string, any>): Promise<Record<string, any>> {
  const uid = user.uid;
  const hid = requiredText(data.householdId, "Household", 128);
  const packageName = appPackage(data.packageName);
  const minutes = wholeNumber(data.dailyLimitMinutes, "Daily limit", 1, MAX_DAILY_MINUTES);
  const incomingLabel = optionalText(data.appLabel, 80);
  const now = Date.now();
  const limitPath = `households/${hid}/limits/${packageName}`;

  await runTransaction(env, async (tx) => {
    const hSnap = await tx.get(householdRef(hid));
    if (!hSnap.exists) throw notFound("That household no longer exists.");
    const h = hSnap.data;
    requireRole({ ...h, id: hid }, uid, "partner");
    const limitSnap = await tx.get(limitPath);
    const metaPath = `households/${hid}/limitMeta/${packageName}`;
    const metaSnap = await tx.get(metaPath);
    const existing = limitSnap.exists ? limitSnap.data : null;
    const appLabel = incomingLabel || String(existing?.appLabel ?? packageName);
    // Every partner save starts a new cap epoch: older top-ups stop counting and outstanding
    // codes for the previous epoch become invalid.
    const nextEpoch = Math.max(Number(metaSnap.exists ? metaSnap.data.capEpoch ?? 0 : 0), Number(existing?.capEpoch ?? 0)) + 1;
    const patch: Record<string, any> = {
      packageName,
      appLabel,
      dailyLimitMinutes: minutes,
      proposedMinutes: existing?.proposedMinutes ?? minutes,
      active: true,
      capEpoch: nextEpoch,
      updatedBy: uid,
      updatedAt: now,
    };
    if (!limitSnap.exists) {
      patch.proposedBy = h.focusUid ?? null;
      patch.proposedAt = now;
    }
    tx.update(metaPath, { packageName, capEpoch: nextEpoch, updatedAt: now });
    tx.update(limitPath, patch);
    tx.update(householdRef(hid), { policyVersion: Number(h.policyVersion ?? 1) + 1, updatedAt: now });
  });

  return { ok: true, serverTime: now };
}

async function removeLimit(env: Env, user: AuthUser, data: Record<string, any>): Promise<Record<string, any>> {
  const uid = user.uid;
  const hid = requiredText(data.householdId, "Household", 128);
  const packageName = appPackage(data.packageName);
  const now = Date.now();
  const limitPath = `households/${hid}/limits/${packageName}`;

  await runTransaction(env, async (tx) => {
    const hSnap = await tx.get(householdRef(hid));
    if (!hSnap.exists) throw notFound("That household no longer exists.");
    const h = hSnap.data;
    requireRole({ ...h, id: hid }, uid, "partner");
    const limitSnap = await tx.get(limitPath);
    const metaPath = `households/${hid}/limitMeta/${packageName}`;
    const metaSnap = await tx.get(metaPath);
    // Advance the per-app epoch on removal too, so re-adding the same app can never revive
    // an older top-up or old code.
    const nextEpoch = Math.max(Number(metaSnap.exists ? metaSnap.data.capEpoch ?? 0 : 0), Number(limitSnap.exists ? limitSnap.data.capEpoch ?? 0 : 0)) + 1;
    tx.update(metaPath, { packageName, capEpoch: nextEpoch, updatedAt: now });
    if (limitSnap.exists) tx.delete(limitPath);
    tx.update(householdRef(hid), { policyVersion: Number(h.policyVersion ?? 1) + 1, updatedAt: now });
  });

  return { ok: true, serverTime: now };
}

// ---------------------------------------------------------------------------------------------
// Unlock requests, one-time codes, remote grants
// ---------------------------------------------------------------------------------------------

interface RequestContext {
  env: Env;
  user: AuthUser;
  data: Record<string, any>;
  background: (task: Promise<unknown>) => void;
}

async function requestUnlock({ env, user, data, background }: RequestContext): Promise<Record<string, any>> {
  const uid = user.uid;
  const hid = requiredText(data.householdId, "Household", 128);
  const packageName = appPackage(data.packageName);
  const incomingLabel = requiredText(data.appLabel, "App name", 80);
  const requestedMinutes = validGrant(data.requestedMinutes, "Requested time");
  const note = optionalText(data.note, 280);
  const now = Date.now();
  const expiresAt = now + REQUEST_TTL_MS;
  const newRequestId = randomId(20);
  const pointerPath = `households/${hid}/openRequests/${packageName}`;

  let existingOpenId: string | null = null;
  let requestLabel = incomingLabel;
  let focusName = "Focus user";

  await runTransaction(env, async (tx) => {
    const hSnap = await tx.get(householdRef(hid));
    if (!hSnap.exists) throw notFound("That household no longer exists.");
    const h = hSnap.data;
    requireRole({ ...h, id: hid }, uid, "focus");
    const limitSnap = await tx.get(`households/${hid}/limits/${packageName}`);
    if (!limitSnap.exists || Number(limitSnap.data.dailyLimitMinutes ?? 0) <= 0) {
      throw conflict("That app has no active daily limit.");
    }
    const pointerSnap = await tx.get(pointerPath);
    if (pointerSnap.exists) {
      const pointerExpiry = Number(pointerSnap.data.expiresAt ?? 0);
      const pointerRequestId = String(pointerSnap.data.requestId ?? "");
      if (pointerRequestId && pointerExpiry > now) {
        existingOpenId = pointerRequestId;
        return;
      }
    }
    focusName = String(h.focusName ?? "Focus user") || "Focus user";
    requestLabel = String(limitSnap.data.appLabel ?? incomingLabel) || incomingLabel;
    tx.set(`households/${hid}/unlockRequests/${newRequestId}`, {
      householdId: hid,
      packageName,
      appLabel: requestLabel,
      requestedMinutes,
      note,
      status: "PENDING",
      grantMinutes: null,
      createdAt: now,
      expiresAt,
      focusUid: uid,
      focusName,
      codeIssuedAt: null,
      codeExpiresAt: null,
      resolvedAt: null,
      redemptionMethod: null,
    });
    tx.update(pointerPath, { requestId: newRequestId, status: "PENDING", expiresAt, packageName });
  });

  if (existingOpenId) return { requestId: existingOpenId, alreadyOpen: true, serverTime: now };

  background(
    sendPushToRole(env, hid, "partner", {
      type: "unlock_request",
      title: "Unlock request",
      body: `${focusName} asked for more time on ${requestLabel}.`,
    }),
  );

  return { requestId: newRequestId, alreadyOpen: false, serverTime: now };
}

async function issueCode({ env, user, data, background }: RequestContext): Promise<Record<string, any>> {
  const uid = user.uid;
  const hid = requiredText(data.householdId, "Household", 128);
  const requestId = requiredText(data.requestId, "Request", 128);
  const grantMinutes = validGrant(data.grantMinutes, "Time option");
  const now = Date.now();
  const code = randomDigits(6);
  const codeHash = await hashCode(env, hid, requestId, code);
  const expiresAt = now + CODE_TTL_MS;
  const requestPath = `households/${hid}/unlockRequests/${requestId}`;
  const secretPath = `households/${hid}/privateCodes/${requestId}`;

  let requestPackage = "";
  let focusName = "Focus user";
  let partnerName = "Your partner";

  await runTransaction(env, async (tx) => {
    const hSnap = await tx.get(householdRef(hid));
    if (!hSnap.exists) throw notFound("That household no longer exists.");
    const h = hSnap.data;
    requireRole({ ...h, id: hid }, uid, "partner");
    const reqSnap = await tx.get(requestPath);
    if (!reqSnap.exists) throw notFound("That unlock request no longer exists.");
    const req = reqSnap.data;
    if (req.householdId !== hid) throw notFound("That unlock request no longer exists.");
    if (req.status !== "PENDING" && req.status !== "CODE_ISSUED") throw conflict("That request is already closed.");
    if (Number(req.expiresAt ?? 0) <= now) throw expired("That request has expired. Ask them to send a fresh request.");

    requestPackage = String(req.packageName ?? "");
    if (!requestPackage) throw conflict("That unlock request has no app attached.");
    focusName = String(req.focusName ?? h.focusName ?? "Focus user") || "Focus user";
    partnerName = String(h.partnerName ?? "Your partner") || "Your partner";

    // Bind the code to the app's current cap epoch. If the partner changes/removes the cap
    // before redemption, the code becomes invalid instead of topping up the new cap.
    const limitSnap = await tx.get(`households/${hid}/limits/${requestPackage}`);
    if (!limitSnap.exists || Number(limitSnap.data.dailyLimitMinutes ?? 0) <= 0) {
      throw conflict("That app has no active daily limit.");
    }
    const capEpoch = Number(limitSnap.data.capEpoch ?? 0);

    tx.set(secretPath, {
      requestId,
      householdId: hid,
      codeHash,
      grantMinutes,
      capEpoch,
      expiresAt,
      attempts: 0,
      maxAttempts: MAX_CODE_ATTEMPTS,
      issuedBy: uid,
      createdAt: now,
    });
    tx.update(requestPath, {
      status: "CODE_ISSUED",
      grantMinutes,
      codeIssuedAt: now,
      codeExpiresAt: expiresAt,
      updatedAt: now,
    });
    tx.update(`households/${hid}/openRequests/${requestPackage}`, {
      requestId,
      status: "CODE_ISSUED",
      expiresAt: Number(req.expiresAt ?? now + REQUEST_TTL_MS),
      packageName: requestPackage,
    });
  });

  background(
    sendPushToRole(env, hid, "focus", {
      type: "code_ready",
      title: "Your unlock code is ready",
      body: `${partnerName} generated a 6-digit code. Open AntiDoomscroller to enter it before it expires.`,
    }),
  );

  return { code, expiresAt, grantMinutes, requestId, serverTime: now };
}

async function remoteGrant({ env, user, data, background }: RequestContext): Promise<Record<string, any>> {
  const uid = user.uid;
  const hid = requiredText(data.householdId, "Household", 128);
  const grantMinutes = validGrant(data.grantMinutes, "Time option");
  const requestId = typeof data.requestId === "string" && data.requestId.trim() ? data.requestId.trim().slice(0, 128) : null;
  const now = Date.now();
  const grantId = randomId(20);

  let packageName = "";
  let appLabel = "";
  let dayKey = "";
  let focusName = "Focus user";
  let partnerName = "Your partner";
  let capEpoch = 0;

  await runTransaction(env, async (tx) => {
    const hSnap = await tx.get(householdRef(hid));
    if (!hSnap.exists) throw notFound("That household no longer exists.");
    const h = hSnap.data;
    requireRole({ ...h, id: hid }, uid, "partner");
    focusName = String(h.focusName ?? "Focus user") || "Focus user";
    partnerName = String(h.partnerName ?? "Your partner") || "Your partner";
    dayKey = dayKeyFor(now, h.timezone ?? "UTC");

    let requestPath: string | null = null;
    let pointerPath: string | null = null;
    let pointerSnap: { exists: boolean; data: Record<string, any> } | null = null;

    if (requestId) {
      requestPath = `households/${hid}/unlockRequests/${requestId}`;
      const reqSnap = await tx.get(requestPath);
      if (!reqSnap.exists) throw notFound("That unlock request no longer exists.");
      const parsed = reqSnap.data;
      if (parsed.householdId !== hid) throw notFound("That unlock request no longer exists.");
      if (parsed.status !== "PENDING" && parsed.status !== "CODE_ISSUED") throw conflict("That request is already closed.");
      if (Number(parsed.expiresAt ?? 0) <= now) {
        throw expired("That request has expired. Ask them to send a fresh request.");
      }
      packageName = String(parsed.packageName ?? "");
      appLabel = String(parsed.appLabel ?? packageName) || packageName;
      if (!packageName) throw conflict("That request has no app attached.");
      // A remote grant is a top-up for the app's *current* cap only. If the cap was removed or
      // changed, the grant attaches to the new epoch (and clients ignore old-epoch top-ups).
      const limitSnap = await tx.get(`households/${hid}/limits/${packageName}`);
      if (!limitSnap.exists || Number(limitSnap.data.dailyLimitMinutes ?? 0) <= 0) {
        throw conflict("That app has no active daily limit.");
      }
      capEpoch = Number(limitSnap.data.capEpoch ?? 0);
      pointerPath = `households/${hid}/openRequests/${packageName}`;
      pointerSnap = await tx.get(pointerPath);
    } else {
      packageName = appPackage(data.packageName);
      const limitSnap = await tx.get(`households/${hid}/limits/${packageName}`);
      if (!limitSnap.exists || Number(limitSnap.data.dailyLimitMinutes ?? 0) <= 0) {
        throw conflict("That app has no active daily limit.");
      }
      capEpoch = Number(limitSnap.data.capEpoch ?? 0);
      appLabel = optionalText(data.appLabel, 80) || String(limitSnap.data.appLabel ?? packageName) || packageName;
    }

    // All reads are done before the first write.
    tx.set(`households/${hid}/grants/${grantId}`, {
      requestId,
      householdId: hid,
      packageName,
      appLabel,
      grantMinutes,
      dayKey,
      capEpoch,
      issuedAt: now,
      redeemedAt: now,
      source: "remote",
      grantedBy: uid,
      focusUid: h.focusUid ?? null,
      focusName,
    });
    if (requestPath && requestId) {
      tx.update(requestPath, {
        status: "REDEEMED",
        grantMinutes,
        resolvedAt: now,
        redemptionMethod: "remote",
        codeExpiresAt: null,
        updatedAt: now,
      });
      tx.delete(`households/${hid}/privateCodes/${requestId}`);
      if (pointerPath && pointerSnap?.exists && pointerSnap.data.requestId === requestId) {
        tx.delete(pointerPath);
      }
    }
  });

  background(
    sendPushToRole(env, hid, "focus", {
      type: "remote_unlock",
      title: "Unlocked remotely",
      body: `${partnerName} added ${grantLabel(grantMinutes)} to ${appLabel}. No code needed.`,
    }),
  );

  return {
    grantId,
    requestId,
    packageName,
    appLabel,
    grantMinutes,
    dayKey,
    capEpoch,
    issuedAt: now,
    redeemedAt: now,
    source: "remote",
    serverTime: now,
  };
}

type RedeemOutcome =
  | {
      ok: true;
      grantId: string;
      packageName: string;
      appLabel: string;
      grantMinutes: number;
      dayKey: string;
      capEpoch: number;
      issuedAt: number;
      redeemedAt: number;
      partnerName: string;
      focusName: string;
    }
  | {
      ok: false;
      reason: "INVALID" | "MAX_ATTEMPTS" | "EXPIRED" | "RATE_LIMITED" | "NO_SECRET" | "STALE_CAP";
      remaining?: number;
    };

async function redeemCode({ env, user, data, background }: RequestContext): Promise<Record<string, any>> {
  const uid = user.uid;
  const hid = requiredText(data.householdId, "Household", 128);
  const requestId = requiredText(data.requestId, "Request", 128);
  const code = requiredText(data.code, "Code", 12);
  if (!/^\d{6}$/.test(code)) throw invalid("Enter the 6-digit code from your partner.");
  const now = Date.now();
  const requestPath = `households/${hid}/unlockRequests/${requestId}`;
  const secretPath = `households/${hid}/privateCodes/${requestId}`;
  const ratePath = `_rateLimits/${uid}`;
  const grantId = randomId(20);
  const computedHash = await hashCode(env, hid, requestId, code);

  const outcome = await runTransaction<RedeemOutcome>(env, async (tx) => {
    const hSnap = await tx.get(householdRef(hid));
    if (!hSnap.exists) throw notFound("That household no longer exists.");
    const h = hSnap.data;
    requireRole({ ...h, id: hid }, uid, "focus");

    const reqSnap = await tx.get(requestPath);
    if (!reqSnap.exists) throw notFound("That unlock request no longer exists.");
    const req = reqSnap.data;
    if (req.householdId !== hid || req.focusUid !== uid) throw notFound("That unlock request no longer exists.");
    if (req.status === "REDEEMED") throw conflict("This request has already been unlocked.");
    if (req.status === "DENIED") throw conflict("Your partner declined this request.");
    if (req.status === "CANCELLED") throw conflict("This request was cancelled.");
    if (req.status !== "CODE_ISSUED") throw conflict("Your partner hasn't generated a code yet.");
    if (Number(req.expiresAt ?? 0) <= now) {
      throw expired("This request has expired. Ask your partner for a new one.");
    }

    const secSnap = await tx.get(secretPath);
    const rateSnap = await tx.get(ratePath);

    // All remaining reads happen before any writes below.
    const packageForPointer = String(req.packageName ?? "");
    const currentLimitSnap = packageForPointer ? await tx.get(`households/${hid}/limits/${packageForPointer}`) : null;
    const pointerPath = packageForPointer ? `households/${hid}/openRequests/${packageForPointer}` : null;
    const pointerSnap = pointerPath ? await tx.get(pointerPath) : null;

    const rateData = rateSnap.exists ? rateSnap.data : {};
    const windowStart = Number(rateData.windowStart ?? 0);
    const inWindow = windowStart > 0 && now - windowStart < USER_FAIL_WINDOW_MS;
    const failures = inWindow ? Number(rateData.failures ?? 0) : 0;
    if (failures >= USER_FAIL_LIMIT) return { ok: false, reason: "RATE_LIMITED" };

    if (!secSnap.exists) return { ok: false, reason: "NO_SECRET" };
    const sec = secSnap.data;

    const resetToPending = () => {
      tx.update(requestPath, {
        status: "PENDING",
        grantMinutes: null,
        codeExpiresAt: null,
        updatedAt: now,
      });
      if (pointerPath && pointerSnap?.exists && pointerSnap.data.requestId === requestId) {
        tx.update(pointerPath, {
          requestId,
          status: "PENDING",
          expiresAt: Number(req.expiresAt ?? now + REQUEST_TTL_MS),
          packageName: packageForPointer,
        });
      }
    };

    const secExpiry = Number(sec.expiresAt ?? 0);
    const codeExpiry = Number(req.codeExpiresAt ?? 0);
    const effectiveExpiry = Math.min(secExpiry || codeExpiry, codeExpiry || secExpiry);
    if (effectiveExpiry <= now) {
      tx.delete(secretPath);
      resetToPending();
      return { ok: false, reason: "EXPIRED" };
    }

    // A code is bound to the cap epoch active when the partner issued it. If the partner has
    // since changed or removed the cap, this code cannot add a top-up to the new cap.
    const activeLimit = currentLimitSnap?.exists && Number(currentLimitSnap.data.dailyLimitMinutes ?? 0) > 0
      ? currentLimitSnap.data
      : null;
    if (!activeLimit || Number(activeLimit.capEpoch ?? 0) !== Number(sec.capEpoch ?? 0)) {
      tx.delete(secretPath);
      resetToPending();
      return { ok: false, reason: "STALE_CAP" };
    }
    const activeCapEpoch = Number(activeLimit.capEpoch ?? 0);

    const expectedHash = String(sec.codeHash ?? "");
    if (!expectedHash || !timingSafeEqualBase64(expectedHash, computedHash)) {
      const attempts = Number(sec.attempts ?? 0) + 1;
      const maxAttempts = Number(sec.maxAttempts ?? MAX_CODE_ATTEMPTS);
      tx.update(ratePath, {
        windowStart: inWindow ? windowStart : now,
        failures: failures + 1,
        updatedAt: now,
      });
      if (attempts >= maxAttempts) {
        tx.delete(secretPath);
        resetToPending();
        return { ok: false, reason: "MAX_ATTEMPTS" };
      }
      tx.update(secretPath, { attempts, updatedAt: now });
      return { ok: false, reason: "INVALID", remaining: Math.max(0, maxAttempts - attempts) };
    }

    const grantMinutes = Number(sec.grantMinutes ?? req.grantMinutes ?? 0);
    if (!ALLOWED_GRANTS.has(grantMinutes)) throw conflict("The grant on this request is no longer valid.");
    const dayKey = dayKeyFor(now, h.timezone ?? "UTC");
    const packageName = packageForPointer;
    const appLabel = String(req.appLabel ?? packageName) || packageName;
    const partnerName = String(h.partnerName ?? "Your partner") || "Your partner";
    const focusName = String(req.focusName ?? h.focusName ?? "Focus user") || "Focus user";
    const codeIssuedAt = Number(req.codeIssuedAt ?? 0);

    tx.set(`households/${hid}/grants/${grantId}`, {
      requestId,
      householdId: hid,
      packageName,
      appLabel,
      grantMinutes,
      dayKey,
      capEpoch: activeCapEpoch,
      issuedAt: codeIssuedAt || now,
      redeemedAt: now,
      source: "code",
      grantedBy: h.partnerUid ?? null,
      focusUid: uid,
      focusName,
    });
    tx.update(requestPath, {
      status: "REDEEMED",
      grantMinutes,
      resolvedAt: now,
      redemptionMethod: "code",
      codeExpiresAt: null,
      updatedAt: now,
    });
    tx.delete(secretPath);
    if (pointerPath && pointerSnap?.exists && pointerSnap.data.requestId === requestId) {
      tx.delete(pointerPath);
    }

    return {
      ok: true,
      grantId,
      packageName,
      appLabel,
      grantMinutes,
      dayKey,
      capEpoch: activeCapEpoch,
      issuedAt: codeIssuedAt || now,
      redeemedAt: now,
      partnerName,
      focusName,
    };
  });

  if (!outcome.ok) {
    switch (outcome.reason) {
      case "RATE_LIMITED":
        throw exhausted("Too many incorrect codes. Try again in a few minutes.");
      case "EXPIRED":
        throw expired("That code has expired. Ask your partner to generate a new one.");
      case "NO_SECRET":
        throw expired("That code has expired. Ask your partner to generate a new one.");
      case "STALE_CAP":
        throw conflict("That code is no longer valid because the app's limit changed. Ask your partner for a new code.");
      case "MAX_ATTEMPTS":
        throw invalid("Incorrect code. No attempts left — ask your partner for a new code.");
      case "INVALID":
        throw invalid(
          `Incorrect code. ${outcome.remaining ?? 0} attempt${outcome.remaining === 1 ? "" : "s"} left.`,
        );
    }
  }

  background(
    sendPushToRole(env, hid, "partner", {
      type: "code_redeemed",
      title: "Code redeemed",
      body: `${outcome.focusName} entered your code. ${outcome.appLabel} got ${grantLabel(outcome.grantMinutes)}.`,
    }),
  );

  return {
    grantId: outcome.grantId,
    packageName: outcome.packageName,
    appLabel: outcome.appLabel,
    grantMinutes: outcome.grantMinutes,
    dayKey: outcome.dayKey,
    capEpoch: outcome.capEpoch,
    issuedAt: outcome.issuedAt,
    redeemedAt: outcome.redeemedAt,
    source: "code",
    serverTime: now,
  };
}

async function closeOpenRequest(
  env: Env,
  user: AuthUser,
  data: Record<string, any>,
  expectedRole: Role,
  nextStatus: "DENIED" | "CANCELLED",
): Promise<{ householdId: string; packageName: string; appLabel: string; focusName: string; partnerName: string; now: number }> {
  const uid = user.uid;
  const hid = requiredText(data.householdId, "Household", 128);
  const requestId = requiredText(data.requestId, "Request", 128);
  const now = Date.now();
  const info = { householdId: hid, packageName: "", appLabel: "", focusName: "", partnerName: "", now };

  await runTransaction(env, async (tx) => {
    const hSnap = await tx.get(householdRef(hid));
    if (!hSnap.exists) throw notFound("That household no longer exists.");
    const h = hSnap.data;
    requireRole({ ...h, id: hid }, uid, expectedRole);
    const reqPath = `households/${hid}/unlockRequests/${requestId}`;
    const reqSnap = await tx.get(reqPath);
    if (!reqSnap.exists) throw notFound("That unlock request no longer exists.");
    const req = reqSnap.data;
    if (req.householdId !== hid) throw notFound("That unlock request no longer exists.");
    if (req.status !== "PENDING" && req.status !== "CODE_ISSUED") throw conflict("That request is already closed.");

    const pointerPath = req.packageName ? `households/${hid}/openRequests/${req.packageName}` : null;
    const pointerSnap = pointerPath ? await tx.get(pointerPath) : null;

    info.packageName = String(req.packageName ?? "");
    info.appLabel = String(req.appLabel ?? info.packageName) || info.packageName;
    info.focusName = String(req.focusName ?? h.focusName ?? "Focus user") || "Focus user";
    info.partnerName = String(h.partnerName ?? "Your partner") || "Your partner";

    tx.update(reqPath, { status: nextStatus, resolvedAt: now, codeExpiresAt: null, updatedAt: now });
    tx.delete(`households/${hid}/privateCodes/${requestId}`);
    if (pointerPath && pointerSnap?.exists && pointerSnap.data.requestId === requestId) {
      tx.delete(pointerPath);
    }
  });

  return info;
}

async function denyRequest({ env, user, data, background }: RequestContext): Promise<Record<string, any>> {
  const info = await closeOpenRequest(env, user, data, "partner", "DENIED");
  background(
    sendPushToRole(env, info.householdId, "focus", {
      type: "request_denied",
      title: "Request declined",
      body: `${info.partnerName} declined your request for ${info.appLabel}.`,
    }),
  );
  return { ok: true, serverTime: info.now };
}

async function cancelRequest({ env, user, data, background }: RequestContext): Promise<Record<string, any>> {
  const info = await closeOpenRequest(env, user, data, "focus", "CANCELLED");
  background(
    sendPushToRole(env, info.householdId, "partner", {
      type: "request_cancelled",
      title: "Request cancelled",
      body: `${info.focusName} cancelled their request for ${info.appLabel}.`,
    }),
  );
  return { ok: true, serverTime: info.now };
}

// ---------------------------------------------------------------------------------------------
// Device sync: clock, protection heartbeat, push tokens, usage summaries
// ---------------------------------------------------------------------------------------------

async function syncClock(_ctx: RequestContext): Promise<Record<string, any>> {
  return { serverTime: Date.now() };
}

async function heartbeat({ env, user, data, background: _bg }: RequestContext): Promise<Record<string, any>> {
  const uid = user.uid;
  const hid = requiredText(data.householdId, "Household", 128);
  const deviceId = requiredText(data.deviceId, "Device", 128);
  const deviceLabel = optionalText(data.deviceLabel, 80) || "Android device";
  const appVersion = optionalText(data.appVersion, 40);
  const fcmToken = optionalText(data.fcmToken, 4096);
  const rawHealth = asRecord(data.health);
  const health = {
    accessibilityEnabled: rawHealth.accessibilityEnabled === true,
    usageAccess: rawHealth.usageAccess === true,
    notificationsEnabled: rawHealth.notificationsEnabled === true,
    batteryExempt: rawHealth.batteryExempt === true,
    isDeviceOwner: rawHealth.isDeviceOwner === true,
    engine: rawHealth.engine === "managed" ? "managed" : "overlay",
  };
  const now = Date.now();

  await runTransaction(env, async (tx) => {
    const hSnap = await tx.get(householdRef(hid));
    if (!hSnap.exists) throw notFound("That household no longer exists.");
    const h = hSnap.data;
    if (!isHouseholdMember(h, uid)) throw forbidden("You are not part of this household.");
    requireRole({ ...h, id: hid }, uid, "focus");
    tx.update(`households/${hid}/devices/${deviceId}`, {
      role: "focus",
      householdId: hid,
      deviceId,
      deviceLabel,
      appVersion,
      health,
      lastSeenAt: now,
      updatedAt: now,
    });
    if (h.focusDeviceId !== deviceId) {
      tx.update(householdRef(hid), { focusDeviceId: deviceId, updatedAt: now });
    }
    if (fcmToken) {
      tx.update(`households/${hid}/privateTokens/${deviceId}`, {
        uid,
        role: "focus",
        token: fcmToken,
        updatedAt: now,
      });
    }
  });

  return { ok: true, serverTime: now };
}

async function registerDevice({ env, user, data }: RequestContext): Promise<Record<string, any>> {
  const uid = user.uid;
  const hid = requiredText(data.householdId, "Household", 128);
  const household = await requireHousehold(env, hid, uid);
  const role: Role = household.focusUid === uid ? "focus" : "partner";
  const deviceId = requiredText(data.deviceId, "Device", 128);
  const fcmToken = requiredText(data.fcmToken, "Push token", 4096);
  const now = Date.now();
  await mergeDoc(env, `households/${hid}/privateTokens/${deviceId}`, {
    uid,
    role,
    token: fcmToken,
    updatedAt: now,
  });
  return { ok: true, role, serverTime: now };
}

async function syncUsage({ env, user, data }: RequestContext): Promise<Record<string, any>> {
  const uid = user.uid;
  const hid = requiredText(data.householdId, "Household", 128);
  const household = await requireHousehold(env, hid, uid);
  requireRole(household, uid, "focus");

  const now = Date.now();
  const timezone = household.timezone ?? "UTC";
  const dayKey = requiredText(data.dayKey, "Day", 10);
  const allowedDays = new Set([
    dayKeyFor(now, timezone),
    dayKeyFor(now - 24 * 60 * 60 * 1000, timezone),
    dayKeyFor(now - 48 * 60 * 60 * 1000, timezone),
  ]);
  if (!allowedDays.has(dayKey)) {
    throw invalid("Usage can only be synced for recent days in the household timezone.");
  }

  const rawApps = asRecord(data.apps);
  const entries = Object.entries(rawApps);
  if (entries.length > 80) throw invalid("Too many apps in one usage summary.");
  const apps: Record<string, number> = {};
  for (const [pkg, value] of entries) {
    if (!PACKAGE_RE.test(pkg)) continue;
    if (typeof value !== "number" || !Number.isFinite(value) || value < 0 || value > 86_400_000) continue;
    apps[pkg] = Math.floor(value);
  }

  await mergeDoc(env, `households/${hid}/usage/${dayKey}`, {
    dayKey,
    apps,
    updatedAt: now,
    focusUid: uid,
  });
  return { ok: true, serverTime: now };
}

// ---------------------------------------------------------------------------------------------
// Router
// ---------------------------------------------------------------------------------------------

const handlers: Record<string, (ctx: RequestContext) => Promise<Record<string, any>>> = {
  createHousehold: (ctx) => createHousehold(ctx.env, ctx.user, ctx.data),
  joinHousehold: (ctx) => joinHousehold(ctx.env, ctx.user, ctx.data),
  rotateInvite: (ctx) => rotateInvite(ctx.env, ctx.user, ctx.data),
  proposeApp: (ctx) => proposeApp(ctx.env, ctx.user, ctx.data),
  removeProposedApp: (ctx) => removeProposedApp(ctx.env, ctx.user, ctx.data),
  setLimit: (ctx) => setLimit(ctx.env, ctx.user, ctx.data),
  removeLimit: (ctx) => removeLimit(ctx.env, ctx.user, ctx.data),
  requestUnlock,
  issueCode,
  remoteGrant,
  redeemCode,
  denyRequest,
  cancelRequest,
  syncClock,
  heartbeat,
  registerDevice,
  syncUsage,
};

export interface WaitUntilContext {
  waitUntil(promise: Promise<unknown>): void;
}

const requestBuckets = new Map<string, { windowStart: number; count: number }>();

/** Best-effort per-isolate request throttle keyed by authenticated uid. */
function allowWorkerRequest(uid: string): boolean {
  const now = Date.now();
  const windowMs = 60_000;
  const bucket = requestBuckets.get(uid);
  if (!bucket || now - bucket.windowStart >= windowMs) {
    if (requestBuckets.size > 5000) requestBuckets.clear();
    requestBuckets.set(uid, { windowStart: now, count: 1 });
    return true;
  }
  if (bucket.count >= REQUESTS_PER_MINUTE) return false;
  bucket.count += 1;
  return true;
}

function json(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "content-type": "application/json; charset=utf-8",
      "cache-control": "no-store",
      "x-content-type-options": "nosniff",
      "x-frame-options": "DENY",
      "referrer-policy": "no-referrer",
      "strict-transport-security": "max-age=31536000; includeSubDomains",
    },
  });
}

export async function handleRequest(request: Request, env: Env, ctx?: WaitUntilContext): Promise<Response> {
  const url = new URL(request.url);

  if (url.pathname === "/" || url.pathname === "/health") {
    return json(200, {
      ok: true,
      service: "antidoomscroller-api",
      projectId: env.FIREBASE_PROJECT_ID,
      time: Date.now(),
    });
  }

  const match = /^\/v1\/([A-Za-z]+)$/.exec(url.pathname);
  if (!match) return json(404, { error: { status: "NOT_FOUND", message: "Not found." } });
  if (request.method !== "POST") {
    return json(405, { error: { status: "METHOD_NOT_ALLOWED", message: "Use POST." } });
  }
  const handler = handlers[match[1]];
  if (!handler) {
    return json(404, { error: { status: "NOT_FOUND", message: "Backend endpoint not found." } });
  }

  // This API is consumed only by the native Android app. Reject browser-origin requests
  // outright (the Worker sends no CORS headers either), which blocks cross-site abuse.
  if (request.headers.get("origin") !== null) {
    return json(403, { error: { status: "PERMISSION_DENIED", message: "Browser origins are not allowed." } });
  }
  const declaredLength = Number(request.headers.get("content-length") || "0");
  if (Number.isFinite(declaredLength) && declaredLength > MAX_BODY_BYTES) {
    return json(413, { error: { status: "PAYLOAD_TOO_LARGE", message: "Request body is too large." } });
  }

  const authHeader = request.headers.get("Authorization") || "";
  if (!authHeader.startsWith("Bearer ")) {
    return json(401, { error: { status: "UNAUTHENTICATED", message: "Sign in first." } });
  }

  const background = (task: Promise<unknown>) => {
    const guarded = task.catch((error) => {
      console.warn("background task failed:", error instanceof Error ? error.message : "unknown error");
    });
    if (ctx) ctx.waitUntil(guarded);
  };

  try {
    const user = await verifyFirebaseIdToken(env, authHeader.slice("Bearer ".length).trim());
    if (!allowWorkerRequest(user.uid)) {
      return json(429, { error: { status: "RESOURCE_EXHAUSTED", message: "Too many requests. Slow down and try again." } });
    }
    let rawText: string;
    try {
      rawText = await request.text();
    } catch {
      throw invalid("Invalid request body.");
    }
    if (rawText.length > MAX_BODY_BYTES) {
      return json(413, { error: { status: "PAYLOAD_TOO_LARGE", message: "Request body is too large." } });
    }
    let rawBody: unknown;
    try {
      rawBody = JSON.parse(rawText);
    } catch {
      throw invalid("Invalid JSON body.");
    }
    if (rawBody === null || typeof rawBody !== "object" || Array.isArray(rawBody)) {
      throw invalid("Invalid request body.");
    }
    const data = asRecord(asRecord(rawBody).data);
    const result = await handler({ env, user, data, background });
    return json(200, { result });
  } catch (error) {
    if (error instanceof ApiError) {
      return json(error.status, { error: { status: error.code, message: error.message } });
    }
    console.error("Unhandled backend error:", error instanceof Error ? error.message : String(error));
    return json(500, {
      error: { status: "INTERNAL", message: "The backend returned an error. Check the Worker logs." },
    });
  }
}
