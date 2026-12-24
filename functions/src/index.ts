/**
 * AntiDoomscroller backend (Firebase Functions v2, Firestore, FCM, Auth).
 *
 * Trust boundary:
 *  - All policy mutations, unlock codes, redemptions and grants happen here.
 *  - Plaintext unlock codes exist only in the issueCode response to the authenticated
 *    partner. Firestore stores only an HMAC hash in a client-unreadable collection.
 *  - The focus user can never generate a code, edit limits, or grant themselves time.
 */
import { initializeApp } from "firebase-admin/app";
import { FieldValue, getFirestore } from "firebase-admin/firestore";
import { getMessaging } from "firebase-admin/messaging";
import { HttpsError, onCall, type CallableRequest } from "firebase-functions/v2/https";
import { setGlobalOptions } from "firebase-functions/v2";
import * as crypto from "crypto";

initializeApp();
const db = getFirestore();
const REGION = "asia-south1";

setGlobalOptions({ region: REGION, maxInstances: 30 });

const CODE_TTL_MS = 5 * 60 * 1000;
const REQUEST_TTL_MS = 2 * 60 * 60 * 1000;
const INVITE_TTL_MS = 24 * 60 * 60 * 1000;
const MAX_CODE_ATTEMPTS = 5;
const USER_FAIL_WINDOW_MS = 15 * 60 * 1000;
const USER_FAIL_LIMIT = 12;
const ALLOWED_GRANTS = new Set([5, 15, 30, 60, -1]);
const MAX_DAILY_MINUTES = 1440;
const PACKAGE_RE = /^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$/;
const INVITE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

type Role = "focus" | "partner";
type RequestStatus = "PENDING" | "CODE_ISSUED" | "REDEEMED" | "DENIED" | "CANCELLED";

interface Household {
  id: string;
  name?: string;
  focusUid?: string | null;
  partnerUid?: string | null;
  focusName?: string;
  partnerName?: string;
  timezone?: string;
  inviteCode?: string | null;
  inviteExpiresAt?: number | null;
  memberUids?: string[];
  policyVersion?: number;
  focusDeviceId?: string | null;
}

interface RequestDoc {
  householdId?: string;
  packageName?: string;
  appLabel?: string;
  requestedMinutes?: number;
  note?: string;
  status?: RequestStatus;
  grantMinutes?: number | null;
  createdAt?: number;
  expiresAt?: number;
  focusUid?: string;
  focusName?: string;
  codeIssuedAt?: number | null;
  codeExpiresAt?: number | null;
  resolvedAt?: number | null;
  redemptionMethod?: string | null;
}

// ---------------------------------------------------------------------------------------------
// Input validation and small helpers
// ---------------------------------------------------------------------------------------------

function uidOf(request: CallableRequest): string {
  if (!request.auth?.uid) {
    throw new HttpsError("unauthenticated", "Sign in first.");
  }
  return request.auth.uid;
}

function asRecord(value: unknown): Record<string, unknown> {
  if (value === null || typeof value !== "object" || Array.isArray(value)) return {};
  return value as Record<string, unknown>;
}

function requiredText(value: unknown, field: string, maxLength: number): string {
  if (typeof value !== "string") {
    throw new HttpsError("invalid-argument", `${field} is required.`);
  }
  const clean = value.trim();
  if (!clean) throw new HttpsError("invalid-argument", `${field} is required.`);
  if (clean.length > maxLength) {
    throw new HttpsError("invalid-argument", `${field} must be at most ${maxLength} characters.`);
  }
  return clean;
}

function optionalText(value: unknown, maxLength: number): string {
  if (value === null || value === undefined) return "";
  if (typeof value !== "string") return "";
  return value.trim().slice(0, maxLength);
}

function wholeNumber(value: unknown, field: string, min: number, max: number): number {
  if (typeof value !== "number" || !Number.isInteger(value) || value < min || value > max) {
    throw new HttpsError("invalid-argument", `${field} must be a whole number between ${min} and ${max}.`);
  }
  return value;
}

function appPackage(value: unknown): string {
  const pkg = requiredText(value, "App package", 200);
  if (!PACKAGE_RE.test(pkg)) {
    throw new HttpsError("invalid-argument", "That app package name doesn't look valid.");
  }
  return pkg;
}

function validTimezone(value: unknown): string {
  const tz = requiredText(value, "Timezone", 64);
  try {
    new Intl.DateTimeFormat("en-US", { timeZone: tz }).format(new Date());
    return tz;
  } catch {
    throw new HttpsError("invalid-argument", "Unknown timezone.");
  }
}

function validGrant(value: unknown, field = "Time option"): number {
  const minutes = wholeNumber(value, field, -1, 1440);
  if (!ALLOWED_GRANTS.has(minutes)) {
    throw new HttpsError("invalid-argument", "Choose 5, 15, 30, 60 minutes, or the rest of today.");
  }
  return minutes;
}

function validRole(value: unknown): Role {
  if (value === "focus" || value === "partner") return value;
  throw new HttpsError("invalid-argument", "Choose whether you are the focus user or the partner.");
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
  let result = "";
  for (let i = 0; i < 6; i += 1) {
    result += INVITE_ALPHABET[crypto.randomInt(0, INVITE_ALPHABET.length)];
  }
  return result;
}

function generateSixDigitCode(): string {
  return crypto.randomInt(0, 1_000_000).toString().padStart(6, "0");
}

function hashCode(pepper: Buffer, householdId: string, requestId: string, code: string): Buffer {
  return crypto
    .createHmac("sha256", pepper)
    .update(`${householdId}:${requestId}:${code}`)
    .digest();
}

function hashesMatch(expectedBase64: string, computed: Buffer): boolean {
  const expected = Buffer.from(expectedBase64, "base64");
  if (expected.length !== computed.length) return false;
  return crypto.timingSafeEqual(expected, computed);
}

function householdRef(householdId: string) {
  return db.collection("households").doc(householdId);
}

function limitRef(householdId: string, packageName: string) {
  return householdRef(householdId).collection("limits").doc(packageName);
}

function requestRef(householdId: string, requestId: string) {
  return householdRef(householdId).collection("unlockRequests").doc(requestId);
}

function openPointerRef(householdId: string, packageName: string) {
  // Hidden pointer used only to enforce one open request per app without composite indexes.
  return householdRef(householdId).collection("openRequests").doc(packageName);
}

function secretRef(householdId: string, requestId: string) {
  // No security rule allows clients to read or write this collection.
  return householdRef(householdId).collection("privateCodes").doc(requestId);
}

function tokenRef(householdId: string, deviceId: string) {
  return householdRef(householdId).collection("privateTokens").doc(deviceId);
}

async function requireHousehold(householdId: unknown, uid: string): Promise<Household> {
  const hid = requiredText(householdId, "Household", 128);
  const snap = await householdRef(hid).get();
  if (!snap.exists) throw new HttpsError("not-found", "That household no longer exists.");
  const data = snap.data() as Household;
  if (!Array.isArray(data.memberUids) || !data.memberUids.includes(uid)) {
    throw new HttpsError("permission-denied", "You are not part of this household.");
  }
  return { ...data, id: hid };
}

function requireRole(household: Household, uid: string, role: Role): void {
  const actual = household.focusUid === uid ? "focus" : household.partnerUid === uid ? "partner" : null;
  if (actual !== role) {
    throw new HttpsError(
      "permission-denied",
      role === "partner"
        ? "Only the accountability partner can do that."
        : "Only the focus user can do that.",
    );
  }
}

async function lookupHouseholdForJoin(inviteCode: string, uid: string): Promise<{ hid: string; code: string }> {
  const code = inviteCode.trim().toUpperCase();
  if (!/^[A-Z0-9]{4,10}$/.test(code)) {
    throw new HttpsError("invalid-argument", "That invite code doesn't look valid.");
  }
  const snap = await db.collection("inviteCodes").doc(code).get();
  if (!snap.exists) {
    throw new HttpsError("invalid-argument", "That invite code isn't valid. Ask your partner for a new one.");
  }
  const hid = String(snap.get("householdId") ?? "");
  if (!hid) throw new HttpsError("invalid-argument", "That invite code isn't valid.");
  void uid;
  return { hid, code };
}

let cachedPepper: Buffer | null = null;

/**
 * The HMAC pepper lives in a server-only Firestore document. Admin SDK access bypasses
 * security rules; no client rule grants access to `_server/**`.
 */
async function getPepper(): Promise<Buffer> {
  if (cachedPepper) return cachedPepper;
  const ref = db.doc("_server/config");
  const encoded = await db.runTransaction(async (tx) => {
    const snap = await tx.get(ref);
    const existing = snap.exists ? snap.get("codePepper") : null;
    if (typeof existing === "string" && existing.length >= 32) return existing;
    const created = crypto.randomBytes(32).toString("base64");
    tx.set(ref, { codePepper: created, createdAt: Date.now() }, { merge: true });
    return created;
  });
  cachedPepper = Buffer.from(encoded, "base64");
  return cachedPepper;
}

// ---------------------------------------------------------------------------------------------
// Push notifications: data-only, never include an unlock code
// ---------------------------------------------------------------------------------------------

async function sendPushToRole(
  householdId: string,
  targetRole: Role,
  data: { type: string; title: string; body: string },
): Promise<void> {
  try {
    const tokensSnap = await householdRef(householdId).collection("privateTokens").limit(50).get();
    const tokens = tokensSnap.docs
      .filter((doc) => doc.get("role") === targetRole)
      .map((doc) => doc.get("token"))
      .filter((token): token is string => typeof token === "string" && token.length > 10)
      .slice(0, 20);
    if (tokens.length === 0) return;
    const response = await getMessaging().sendEachForMulticast({
      tokens,
      data,
      android: { priority: "high" },
    });
    // Remove tokens FCM reports as permanently invalid.
    const deletions: Promise<unknown>[] = [];
    response.responses.forEach((result, index) => {
      const code = result.error?.code;
      if (
        code === "messaging/registration-token-not-registered" ||
        code === "messaging/invalid-registration-token"
      ) {
        const doc = tokensSnap.docs.find((candidate) => candidate.get("token") === tokens[index]);
        if (doc) deletions.push(doc.ref.delete());
      }
    });
    await Promise.allSettled(deletions);
  } catch (error) {
    // Notification failure must never fail the unlock transaction.
    console.warn("push delivery failed", error instanceof Error ? error.message : "unknown error");
  }
}

// ---------------------------------------------------------------------------------------------
// Household setup
// ---------------------------------------------------------------------------------------------

export const createHousehold = onCall(async (request) => {
  const uid = uidOf(request);
  const data = asRecord(request.data);
  const role = validRole(data.role);
  const displayName = requiredText(data.displayName, "Name", 50);
  const timezone = validTimezone(data.timezone);
  const now = Date.now();

  const existing = await db
    .collection("households")
    .where("memberUids", "array-contains", uid)
    .limit(1)
    .get();
  if (!existing.empty) {
    throw new HttpsError("failed-precondition", "You are already part of a household.");
  }

  const newHouseholdRef = db.collection("households").doc();
  const indexRef = db.doc(`_userHouseholds/${uid}`);
  let inviteCode = "";
  const expiresAt = now + INVITE_TTL_MS;

  await db.runTransaction(async (tx) => {
    const indexSnap = await tx.get(indexRef);
    if (indexSnap.exists) {
      throw new HttpsError("failed-precondition", "You are already part of a household.");
    }
    for (let attempt = 0; attempt < 6 && !inviteCode; attempt += 1) {
      const candidate = generateInviteCode();
      const inviteSnap = await tx.get(db.collection("inviteCodes").doc(candidate));
      if (!inviteSnap.exists) inviteCode = candidate;
    }
    if (!inviteCode) {
      throw new HttpsError("aborted", "Could not allocate an invite code. Please try again.");
    }
    tx.set(newHouseholdRef, {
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
    tx.set(db.collection("inviteCodes").doc(inviteCode), {
      householdId: newHouseholdRef.id,
      createdBy: uid,
      createdAt: now,
      expiresAt,
    });
    tx.set(indexRef, { householdId: newHouseholdRef.id, role, joinedAt: now });
  });

  return {
    householdId: newHouseholdRef.id,
    inviteCode,
    expiresAt,
    role,
    timezone,
    serverTime: now,
  };
});

export const joinHousehold = onCall(async (request) => {
  const uid = uidOf(request);
  const data = asRecord(request.data);
  const displayName = requiredText(data.displayName, "Name", 50);
  const code = requiredText(data.inviteCode, "Invite code", 16).toUpperCase();
  const { hid } = await lookupHouseholdForJoin(code, uid);
  const now = Date.now();
  const inviteRef = db.collection("inviteCodes").doc(code);
  const hRef = householdRef(hid);
  const indexRef = db.doc(`_userHouseholds/${uid}`);
  let joinedRole: Role = "focus";

  await db.runTransaction(async (tx) => {
    const inviteSnap = await tx.get(inviteRef);
    const householdSnap = await tx.get(hRef);
    const indexSnap = await tx.get(indexRef);

    if (indexSnap.exists) {
      throw new HttpsError("failed-precondition", "You are already part of a household.");
    }
    if (!inviteSnap.exists || inviteSnap.get("householdId") !== hid) {
      throw new HttpsError("invalid-argument", "That invite code isn't valid. Ask your partner for a new one.");
    }
    if (!householdSnap.exists) {
      throw new HttpsError("not-found", "That household no longer exists.");
    }
    const h = householdSnap.data() as Household;
    if (h.focusUid === uid || h.partnerUid === uid) {
      throw new HttpsError("failed-precondition", "You are already part of this household.");
    }
    if (h.focusUid && h.partnerUid) {
      throw new HttpsError("failed-precondition", "That household already has two people.");
    }
    const expiry = Number(inviteSnap.get("expiresAt") ?? h.inviteExpiresAt ?? 0);
    if (expiry > 0 && expiry <= now) {
      throw new HttpsError("deadline-exceeded", "That invite code has expired. Ask for a fresh one.");
    }
    if (h.inviteCode && h.inviteCode !== code) {
      throw new HttpsError("invalid-argument", "That invite code was replaced. Ask for the latest one.");
    }

    const updates: Record<string, unknown> = {
      memberUids: FieldValue.arrayUnion(uid),
      inviteCode: null,
      inviteExpiresAt: null,
      policyVersion: (h.policyVersion ?? 1) + 1,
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
    tx.update(hRef, updates);
    tx.delete(inviteRef);
    tx.set(indexRef, { householdId: hid, role: joinedRole, joinedAt: now });
  });

  return { householdId: hid, role: joinedRole, serverTime: now };
});

export const rotateInvite = onCall(async (request) => {
  const uid = uidOf(request);
  const data = asRecord(request.data);
  const hid = requiredText(data.householdId, "Household", 128);
  const now = Date.now();
  const hRef = householdRef(hid);
  const expiresAt = now + INVITE_TTL_MS;
  let newCode = "";
  let oldCode: string | null = null;

  await db.runTransaction(async (tx) => {
    const hSnap = await tx.get(hRef);
    if (!hSnap.exists) throw new HttpsError("not-found", "That household no longer exists.");
    const h = hSnap.data() as Household;
    if (!Array.isArray(h.memberUids) || !h.memberUids.includes(uid)) {
      throw new HttpsError("permission-denied", "You are not part of this household.");
    }
    if (h.focusUid && h.partnerUid) {
      throw new HttpsError("failed-precondition", "Both people have already joined. No invite is needed.");
    }
    oldCode = typeof h.inviteCode === "string" ? h.inviteCode : null;
    if (oldCode) await tx.get(db.collection("inviteCodes").doc(oldCode));
    for (let attempt = 0; attempt < 6 && !newCode; attempt += 1) {
      const candidate = generateInviteCode();
      if (candidate === oldCode) continue;
      const candidateSnap = await tx.get(db.collection("inviteCodes").doc(candidate));
      if (!candidateSnap.exists) newCode = candidate;
    }
    if (!newCode) {
      throw new HttpsError("aborted", "Could not allocate an invite code. Please try again.");
    }
    if (oldCode) tx.delete(db.collection("inviteCodes").doc(oldCode));
    tx.set(db.collection("inviteCodes").doc(newCode), {
      householdId: hid,
      createdBy: uid,
      createdAt: now,
      expiresAt,
    });
    tx.update(hRef, { inviteCode: newCode, inviteExpiresAt: expiresAt, updatedAt: now });
  });

  return { inviteCode: newCode, expiresAt, serverTime: now };
});

// ---------------------------------------------------------------------------------------------
// Limits: focus proposes, partner controls active caps
// ---------------------------------------------------------------------------------------------

export const proposeApp = onCall(async (request) => {
  const uid = uidOf(request);
  const data = asRecord(request.data);
  const hid = requiredText(data.householdId, "Household", 128);
  const packageName = appPackage(data.packageName);
  const appLabel = requiredText(data.appLabel, "App name", 80);
  const proposedMinutes = wholeNumber(data.proposedMinutes ?? 60, "Proposed minutes", 1, MAX_DAILY_MINUTES);
  const now = Date.now();
  const hRef = householdRef(hid);
  const lRef = limitRef(hid, packageName);

  await db.runTransaction(async (tx) => {
    const hSnap = await tx.get(hRef);
    if (!hSnap.exists) throw new HttpsError("not-found", "That household no longer exists.");
    const h = hSnap.data() as Household;
    requireRole({ ...h, id: hid }, uid, "focus");
    const limitSnap = await tx.get(lRef);
    const existing = limitSnap.exists ? limitSnap.data() : null;
    if (existing && Number(existing.dailyLimitMinutes ?? 0) > 0) {
      // An active cap is partner-owned. The focus user may refresh the label only.
      tx.update(lRef, { appLabel, updatedAt: now });
    } else {
      tx.set(
        lRef,
        {
          packageName,
          appLabel,
          dailyLimitMinutes: 0,
          proposedMinutes,
          active: false,
          proposedBy: uid,
          proposedAt: existing?.proposedAt ?? now,
          updatedAt: now,
        },
        { merge: true },
      );
    }
    tx.update(hRef, { policyVersion: (h.policyVersion ?? 1) + 1, updatedAt: now });
  });

  return { ok: true, serverTime: now };
});

export const removeProposedApp = onCall(async (request) => {
  const uid = uidOf(request);
  const data = asRecord(request.data);
  const hid = requiredText(data.householdId, "Household", 128);
  const packageName = appPackage(data.packageName);
  const now = Date.now();
  const hRef = householdRef(hid);
  const lRef = limitRef(hid, packageName);

  await db.runTransaction(async (tx) => {
    const hSnap = await tx.get(hRef);
    if (!hSnap.exists) throw new HttpsError("not-found", "That household no longer exists.");
    const h = hSnap.data() as Household;
    requireRole({ ...h, id: hid }, uid, "focus");
    const limitSnap = await tx.get(lRef);
    if (!limitSnap.exists) return;
    if (Number(limitSnap.get("dailyLimitMinutes") ?? 0) > 0) {
      throw new HttpsError("permission-denied", "Only your partner can remove an active limit.");
    }
    tx.delete(lRef);
    tx.update(hRef, { policyVersion: (h.policyVersion ?? 1) + 1, updatedAt: now });
  });

  return { ok: true, serverTime: now };
});

export const setLimit = onCall(async (request) => {
  const uid = uidOf(request);
  const data = asRecord(request.data);
  const hid = requiredText(data.householdId, "Household", 128);
  const packageName = appPackage(data.packageName);
  const minutes = wholeNumber(data.dailyLimitMinutes, "Daily limit", 1, MAX_DAILY_MINUTES);
  const incomingLabel = optionalText(data.appLabel, 80);
  const now = Date.now();
  const hRef = householdRef(hid);
  const lRef = limitRef(hid, packageName);

  await db.runTransaction(async (tx) => {
    const hSnap = await tx.get(hRef);
    if (!hSnap.exists) throw new HttpsError("not-found", "That household no longer exists.");
    const h = hSnap.data() as Household;
    requireRole({ ...h, id: hid }, uid, "partner");
    const limitSnap = await tx.get(lRef);
    const existing = limitSnap.exists ? limitSnap.data() : null;
    const appLabel = incomingLabel || String(existing?.appLabel ?? packageName);
    tx.set(
      lRef,
      {
        packageName,
        appLabel,
        dailyLimitMinutes: minutes,
        proposedMinutes: existing?.proposedMinutes ?? minutes,
        active: true,
        updatedBy: uid,
        updatedAt: now,
        ...(limitSnap.exists ? {} : { proposedBy: h.focusUid ?? null, proposedAt: now }),
      },
      { merge: true },
    );
    tx.update(hRef, { policyVersion: (h.policyVersion ?? 1) + 1, updatedAt: now });
  });

  return { ok: true, serverTime: now };
});

export const removeLimit = onCall(async (request) => {
  const uid = uidOf(request);
  const data = asRecord(request.data);
  const hid = requiredText(data.householdId, "Household", 128);
  const packageName = appPackage(data.packageName);
  const now = Date.now();
  const hRef = householdRef(hid);
  const lRef = limitRef(hid, packageName);

  await db.runTransaction(async (tx) => {
    const hSnap = await tx.get(hRef);
    if (!hSnap.exists) throw new HttpsError("not-found", "That household no longer exists.");
    const h = hSnap.data() as Household;
    requireRole({ ...h, id: hid }, uid, "partner");
    const limitSnap = await tx.get(lRef);
    if (limitSnap.exists) tx.delete(lRef);
    tx.update(hRef, { policyVersion: (h.policyVersion ?? 1) + 1, updatedAt: now });
  });

  return { ok: true, serverTime: now };
});

// ---------------------------------------------------------------------------------------------
// Unlock requests, one-time codes, remote grants
// ---------------------------------------------------------------------------------------------

export const requestUnlock = onCall(async (request) => {
  const uid = uidOf(request);
  const data = asRecord(request.data);
  const hid = requiredText(data.householdId, "Household", 128);
  const packageName = appPackage(data.packageName);
  const appLabel = requiredText(data.appLabel, "App name", 80);
  const requestedMinutes = validGrant(data.requestedMinutes, "Requested time");
  const note = optionalText(data.note, 280);
  const now = Date.now();
  const expiresAt = now + REQUEST_TTL_MS;
  const hRef = householdRef(hid);
  const lRef = limitRef(hid, packageName);
  const newRequestRef = hRef.collection("unlockRequests").doc();
  const pointer = openPointerRef(hid, packageName);
  let existingOpenId: string | null = null;
  let focusName = "Focus user";
  let label = appLabel;

  await db.runTransaction(async (tx) => {
    const hSnap = await tx.get(hRef);
    if (!hSnap.exists) throw new HttpsError("not-found", "That household no longer exists.");
    const h = hSnap.data() as Household;
    requireRole({ ...h, id: hid }, uid, "focus");
    const limitSnap = await tx.get(lRef);
    if (!limitSnap.exists || Number(limitSnap.get("dailyLimitMinutes") ?? 0) <= 0) {
      throw new HttpsError("failed-precondition", "That app has no active daily limit.");
    }
    const pointerSnap = await tx.get(pointer);
    if (pointerSnap.exists) {
      const pointerExpiry = Number(pointerSnap.get("expiresAt") ?? 0);
      const pointerRequestId = String(pointerSnap.get("requestId") ?? "");
      if (pointerRequestId && pointerExpiry > now) {
        existingOpenId = pointerRequestId;
        return;
      }
    }
    focusName = String(h.focusName ?? "Focus user") || "Focus user";
    label = String(limitSnap.get("appLabel") ?? appLabel) || appLabel;
    tx.set(newRequestRef, {
      householdId: hid,
      packageName,
      appLabel: label,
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
    } satisfies RequestDoc);
    tx.set(pointer, { requestId: newRequestRef.id, status: "PENDING", expiresAt, packageName });
  });

  if (existingOpenId) {
    return { requestId: existingOpenId, alreadyOpen: true, serverTime: now };
  }

  void sendPushToRole(hid, "partner", {
    type: "unlock_request",
    title: "Unlock request",
    body: `${focusName} asked for more time on ${label}.`,
  });

  return { requestId: newRequestRef.id, alreadyOpen: false, serverTime: now };
});

export const issueCode = onCall(async (request) => {
  const uid = uidOf(request);
  const data = asRecord(request.data);
  const hid = requiredText(data.householdId, "Household", 128);
  const requestId = requiredText(data.requestId, "Request", 128);
  const grantMinutes = validGrant(data.grantMinutes, "Time option");
  const now = Date.now();
  const hRef = householdRef(hid);
  const reqRef = requestRef(hid, requestId);
  const secRef = secretRef(hid, requestId);
  const pepper = await getPepper();
  const code = generateSixDigitCode();
  const codeHash = hashCode(pepper, hid, requestId, code);
  const expiresAt = now + CODE_TTL_MS;
  let requestPackage = "";
  let focusName = "Focus user";
  let partnerName = "Your partner";

  await db.runTransaction(async (tx) => {
    const hSnap = await tx.get(hRef);
    if (!hSnap.exists) throw new HttpsError("not-found", "That household no longer exists.");
    const h = hSnap.data() as Household;
    requireRole({ ...h, id: hid }, uid, "partner");
    const reqSnap = await tx.get(reqRef);
    if (!reqSnap.exists) throw new HttpsError("not-found", "That unlock request no longer exists.");
    const reqData = reqSnap.data() as RequestDoc;
    if (reqData.householdId !== hid) throw new HttpsError("not-found", "That unlock request no longer exists.");
    if (reqData.status !== "PENDING" && reqData.status !== "CODE_ISSUED") {
      throw new HttpsError("failed-precondition", "That request is already closed.");
    }
    if (Number(reqData.expiresAt ?? 0) <= now) {
      throw new HttpsError("deadline-exceeded", "That request has expired. Ask them to send a fresh request.");
    }

    requestPackage = String(reqData.packageName ?? "");
    focusName = String(reqData.focusName ?? h.focusName ?? "Focus user") || "Focus user";
    partnerName = String(h.partnerName ?? "Your partner") || "Your partner";

    tx.set(secRef, {
      requestId,
      householdId: hid,
      codeHash: codeHash.toString("base64"),
      grantMinutes,
      expiresAt,
      attempts: 0,
      maxAttempts: MAX_CODE_ATTEMPTS,
      issuedBy: uid,
      createdAt: now,
    });
    tx.update(reqRef, {
      status: "CODE_ISSUED",
      grantMinutes,
      codeIssuedAt: now,
      codeExpiresAt: expiresAt,
      updatedAt: now,
    });
    // Keep the hidden dedupe pointer aligned with the current request.
    tx.set(openPointerRef(hid, requestPackage), {
      requestId,
      status: "CODE_ISSUED",
      expiresAt: Number(reqData.expiresAt ?? now + REQUEST_TTL_MS),
      packageName: requestPackage,
    });
  });

  void sendPushToRole(hid, "focus", {
    type: "code_ready",
    title: "Your unlock code is ready",
    body: `${partnerName} generated a 6-digit code. Open AntiDoomscroller to enter it before it expires.`,
  });

  return {
    code,
    expiresAt,
    grantMinutes,
    requestId,
    serverTime: now,
  };
});

export const remoteGrant = onCall(async (request) => {
  const uid = uidOf(request);
  const data = asRecord(request.data);
  const hid = requiredText(data.householdId, "Household", 128);
  const grantMinutes = validGrant(data.grantMinutes, "Time option");
  const requestId = typeof data.requestId === "string" && data.requestId.trim()
    ? data.requestId.trim().slice(0, 128)
    : null;
  const now = Date.now();
  const hRef = householdRef(hid);
  const grantRef = hRef.collection("grants").doc();
  let packageName = "";
  let appLabel = "";
  let dayKey = "";
  let focusName = "Focus user";
  let partnerName = "Your partner";

  await db.runTransaction(async (tx) => {
    const hSnap = await tx.get(hRef);
    if (!hSnap.exists) throw new HttpsError("not-found", "That household no longer exists.");
    const h = hSnap.data() as Household;
    requireRole({ ...h, id: hid }, uid, "partner");
    focusName = String(h.focusName ?? "Focus user") || "Focus user";
    partnerName = String(h.partnerName ?? "Your partner") || "Your partner";
    dayKey = dayKeyFor(now, h.timezone ?? "UTC");

    let reqRefForWrite: FirebaseFirestore.DocumentReference | null = null;
    let reqData: RequestDoc | null = null;
    let pointerForWrite: FirebaseFirestore.DocumentReference | null = null;
    let pointerSnapForWrite: FirebaseFirestore.DocumentSnapshot | null = null;

    if (requestId) {
      reqRefForWrite = requestRef(hid, requestId);
      const reqSnap = await tx.get(reqRefForWrite);
      if (!reqSnap.exists) throw new HttpsError("not-found", "That unlock request no longer exists.");
      const parsed = reqSnap.data() as RequestDoc;
      if (parsed.householdId !== hid) throw new HttpsError("not-found", "That unlock request no longer exists.");
      if (parsed.status !== "PENDING" && parsed.status !== "CODE_ISSUED") {
        throw new HttpsError("failed-precondition", "That request is already closed.");
      }
      if (Number(parsed.expiresAt ?? 0) <= now) {
        throw new HttpsError("deadline-exceeded", "That request has expired. Ask them to send a fresh request.");
      }
      reqData = parsed;
      packageName = String(parsed.packageName ?? "");
      appLabel = String(parsed.appLabel ?? packageName) || packageName;
      if (!packageName) throw new HttpsError("failed-precondition", "That request has no app attached.");
      pointerForWrite = openPointerRef(hid, packageName);
      pointerSnapForWrite = await tx.get(pointerForWrite);
    } else {
      packageName = appPackage(data.packageName);
      const limitSnap = await tx.get(limitRef(hid, packageName));
      if (!limitSnap.exists || Number(limitSnap.get("dailyLimitMinutes") ?? 0) <= 0) {
        throw new HttpsError("failed-precondition", "That app has no active daily limit.");
      }
      appLabel = optionalText(data.appLabel, 80) || String(limitSnap.get("appLabel") ?? packageName) || packageName;
    }

    // All reads are done before the first write.
    tx.set(grantRef, {
      requestId,
      householdId: hid,
      packageName,
      appLabel,
      grantMinutes,
      dayKey,
      issuedAt: now,
      redeemedAt: now,
      source: "remote",
      grantedBy: uid,
      focusUid: h.focusUid ?? null,
      focusName,
    });
    if (reqRefForWrite && reqData) {
      tx.update(reqRefForWrite, {
        status: "REDEEMED",
        grantMinutes,
        resolvedAt: now,
        redemptionMethod: "remote",
        codeExpiresAt: null,
        updatedAt: now,
      });
      tx.delete(secretRef(hid, reqRefForWrite.id));
      if (pointerForWrite && pointerSnapForWrite?.exists && pointerSnapForWrite.get("requestId") === reqRefForWrite.id) {
        tx.delete(pointerForWrite);
      }
    }
  });

  void sendPushToRole(hid, "focus", {
    type: "remote_unlock",
    title: "Unlocked remotely",
    body: `${partnerName} added ${grantLabel(grantMinutes)} to ${appLabel}. No code needed.`,
  });

  return {
    grantId: grantRef.id,
    requestId,
    packageName,
    appLabel,
    grantMinutes,
    dayKey,
    issuedAt: now,
    redeemedAt: now,
    source: "remote",
    serverTime: now,
  };
});

type RedeemOutcome =
  | { ok: true; grantId: string; packageName: string; appLabel: string; grantMinutes: number; dayKey: string; issuedAt: number; redeemedAt: number; partnerName: string; focusName: string }
  | { ok: false; reason: "INVALID" | "MAX_ATTEMPTS" | "EXPIRED" | "RATE_LIMITED"; remaining?: number };

export const redeemCode = onCall(async (request) => {
  const uid = uidOf(request);
  const data = asRecord(request.data);
  const hid = requiredText(data.householdId, "Household", 128);
  const requestId = requiredText(data.requestId, "Request", 128);
  const code = requiredText(data.code, "Code", 12);
  if (!/^\d{6}$/.test(code)) {
    throw new HttpsError("invalid-argument", "Enter the 6-digit code from your partner.");
  }
  const now = Date.now();
  const pepper = await getPepper();
  const hRef = householdRef(hid);
  const reqRef = requestRef(hid, requestId);
  const secRef = secretRef(hid, requestId);
  const rateRef = db.doc(`_rateLimits/${uid}`);
  const grantRef = hRef.collection("grants").doc();

  const outcome = await db.runTransaction<RedeemOutcome>(async (tx) => {
    const hSnap = await tx.get(hRef);
    if (!hSnap.exists) throw new HttpsError("not-found", "That household no longer exists.");
    const h = hSnap.data() as Household;
    requireRole({ ...h, id: hid }, uid, "focus");

    const reqSnap = await tx.get(reqRef);
    if (!reqSnap.exists) throw new HttpsError("not-found", "That unlock request no longer exists.");
    const reqData = reqSnap.data() as RequestDoc;
    if (reqData.householdId !== hid || reqData.focusUid !== uid) {
      throw new HttpsError("not-found", "That unlock request no longer exists.");
    }
    if (reqData.status === "REDEEMED") {
      throw new HttpsError("failed-precondition", "This request has already been unlocked.");
    }
    if (reqData.status === "DENIED") throw new HttpsError("failed-precondition", "Your partner declined this request.");
    if (reqData.status === "CANCELLED") throw new HttpsError("failed-precondition", "This request was cancelled.");
    if (reqData.status !== "CODE_ISSUED") {
      throw new HttpsError("failed-precondition", "Your partner hasn't generated a code yet.");
    }
    if (Number(reqData.expiresAt ?? 0) <= now) {
      throw new HttpsError("deadline-exceeded", "This request has expired. Ask your partner for a new one.");
    }

    const secSnap = await tx.get(secRef);
    const rateSnap = await tx.get(rateRef);

    // Rate limit failed attempts across all requests for this user.
    const rateData = rateSnap.exists ? rateSnap.data() ?? {} : {};
    const windowStart = Number(rateData.windowStart ?? 0);
    const inWindow = windowStart > 0 && now - windowStart < USER_FAIL_WINDOW_MS;
    const failures = inWindow ? Number(rateData.failures ?? 0) : 0;
    if (failures >= USER_FAIL_LIMIT) {
      return { ok: false, reason: "RATE_LIMITED" };
    }

    const pointer = reqData.packageName ? openPointerRef(hid, reqData.packageName) : null;
    const pointerSnap = pointer ? await tx.get(pointer) : null;

    if (!secSnap.exists) {
      return { ok: false, reason: "EXPIRED" };
    }
    const secData = secSnap.data() ?? {};
    const expiresAt = Number(secData.expiresAt ?? 0);
    const codeIssuedAt = Number(reqData.codeIssuedAt ?? 0);
    const effectiveExpiry = Math.min(
      expiresAt || Number(reqData.codeExpiresAt ?? 0),
      Number(reqData.codeExpiresAt ?? expiresAt),
    );

    const resetToPending = () => {
      tx.update(reqRef, {
        status: "PENDING",
        grantMinutes: null,
        codeExpiresAt: null,
        updatedAt: now,
      });
      if (pointer && pointerSnap?.exists && pointerSnap.get("requestId") === requestId) {
        tx.set(pointer, {
          requestId,
          status: "PENDING",
          expiresAt: Number(reqData.expiresAt ?? now + REQUEST_TTL_MS),
          packageName: reqData.packageName,
        });
      }
    };

    if (effectiveExpiry <= now) {
      // All reads for this path are complete; expire this code and let them request another.
      tx.delete(secRef);
      resetToPending();
      return { ok: false, reason: "EXPIRED" };
    }

    const expectedHash = String(secData.codeHash ?? "");
    const computed = hashCode(pepper, hid, requestId, code);
    if (!expectedHash || !hashesMatch(expectedHash, computed)) {
      const attempts = Number(secData.attempts ?? 0) + 1;
      const maxAttempts = Number(secData.maxAttempts ?? MAX_CODE_ATTEMPTS);
      const nextFailures = failures + 1;
      tx.set(
        rateRef,
        { windowStart: inWindow ? windowStart : now, failures: nextFailures, updatedAt: now },
        { merge: true },
      );
      if (attempts >= maxAttempts) {
        tx.delete(secRef);
        resetToPending();
        return { ok: false, reason: "MAX_ATTEMPTS" };
      }
      tx.update(secRef, { attempts, updatedAt: now });
      return { ok: false, reason: "INVALID", remaining: Math.max(0, maxAttempts - attempts) };
    }

    const grantMinutes = Number(secData.grantMinutes ?? reqData.grantMinutes ?? 0);
    if (!ALLOWED_GRANTS.has(grantMinutes)) {
      throw new HttpsError("failed-precondition", "The grant on this request is no longer valid.");
    }
    const dayKey = dayKeyFor(now, h.timezone ?? "UTC");
    const packageName = String(reqData.packageName ?? "");
    const appLabel = String(reqData.appLabel ?? packageName) || packageName;
    const partnerName = String(h.partnerName ?? "Your partner") || "Your partner";
    const focusName = String(reqData.focusName ?? h.focusName ?? "Focus user") || "Focus user";

    tx.set(grantRef, {
      requestId,
      householdId: hid,
      packageName,
      appLabel,
      grantMinutes,
      dayKey,
      issuedAt: codeIssuedAt || now,
      redeemedAt: now,
      source: "code",
      grantedBy: h.partnerUid ?? null,
      focusUid: uid,
      focusName,
    });
    tx.update(reqRef, {
      status: "REDEEMED",
      grantMinutes,
      resolvedAt: now,
      redemptionMethod: "code",
      codeExpiresAt: null,
      updatedAt: now,
    });
    tx.delete(secRef);
    if (pointer && pointerSnap?.exists && pointerSnap.get("requestId") === requestId) {
      tx.delete(pointer);
    }
    return {
      ok: true,
      grantId: grantRef.id,
      packageName,
      appLabel,
      grantMinutes,
      dayKey,
      issuedAt: codeIssuedAt || now,
      redeemedAt: now,
      partnerName,
      focusName,
    };
  });

  if (!outcome.ok) {
    switch (outcome.reason) {
      case "RATE_LIMITED":
        throw new HttpsError("resource-exhausted", "Too many incorrect codes. Try again in a few minutes.");
      case "EXPIRED":
        throw new HttpsError("deadline-exceeded", "That code has expired. Ask your partner to generate a new one.");
      case "MAX_ATTEMPTS":
        throw new HttpsError("invalid-argument", "Incorrect code. No attempts left — ask your partner for a new code.");
      case "INVALID":
        throw new HttpsError(
          "invalid-argument",
          `Incorrect code. ${outcome.remaining ?? 0} attempt${outcome.remaining === 1 ? "" : "s"} left.`,
        );
    }
  }

  void sendPushToRole(hid, "partner", {
    type: "code_redeemed",
    title: "Code redeemed",
    body: `${outcome.focusName} entered your code. ${outcome.appLabel} got ${grantLabel(outcome.grantMinutes)}.`,
  });

  return {
    grantId: outcome.grantId,
    packageName: outcome.packageName,
    appLabel: outcome.appLabel,
    grantMinutes: outcome.grantMinutes,
    dayKey: outcome.dayKey,
    issuedAt: outcome.issuedAt,
    redeemedAt: outcome.redeemedAt,
    source: "code",
    serverTime: now,
  };
});

async function closeOpenRequest(
  request: CallableRequest,
  expectedRole: Role,
  nextStatus: "DENIED" | "CANCELLED",
): Promise<{ householdId: string; packageName: string; appLabel: string; focusName: string; partnerName: string; now: number }> {
  const uid = uidOf(request);
  const data = asRecord(request.data);
  const hid = requiredText(data.householdId, "Household", 128);
  const requestId = requiredText(data.requestId, "Request", 128);
  const now = Date.now();
  const hRef = householdRef(hid);
  const reqRef = requestRef(hid, requestId);
  const info = { householdId: hid, packageName: "", appLabel: "", focusName: "", partnerName: "", now };

  await db.runTransaction(async (tx) => {
    const hSnap = await tx.get(hRef);
    if (!hSnap.exists) throw new HttpsError("not-found", "That household no longer exists.");
    const h = hSnap.data() as Household;
    requireRole({ ...h, id: hid }, uid, expectedRole);
    const reqSnap = await tx.get(reqRef);
    if (!reqSnap.exists) throw new HttpsError("not-found", "That unlock request no longer exists.");
    const reqData = reqSnap.data() as RequestDoc;
    if (reqData.householdId !== hid) throw new HttpsError("not-found", "That unlock request no longer exists.");
    if (reqData.status !== "PENDING" && reqData.status !== "CODE_ISSUED") {
      throw new HttpsError("failed-precondition", "That request is already closed.");
    }
    const pointer = reqData.packageName ? openPointerRef(hid, reqData.packageName) : null;
    const pointerSnap = pointer ? await tx.get(pointer) : null;

    info.packageName = String(reqData.packageName ?? "");
    info.appLabel = String(reqData.appLabel ?? info.packageName) || info.packageName;
    info.focusName = String(reqData.focusName ?? h.focusName ?? "Focus user") || "Focus user";
    info.partnerName = String(h.partnerName ?? "Your partner") || "Your partner";

    tx.update(reqRef, {
      status: nextStatus,
      resolvedAt: now,
      codeExpiresAt: null,
      updatedAt: now,
    });
    tx.delete(secretRef(hid, requestId));
    if (pointer && pointerSnap?.exists && pointerSnap.get("requestId") === requestId) {
      tx.delete(pointer);
    }
  });

  return info;
}

export const denyRequest = onCall(async (request) => {
  const info = await closeOpenRequest(request, "partner", "DENIED");
  void sendPushToRole(info.householdId, "focus", {
    type: "request_denied",
    title: "Request declined",
    body: `${info.partnerName} declined your request for ${info.appLabel}.`,
  });
  return { ok: true, serverTime: info.now };
});

export const cancelRequest = onCall(async (request) => {
  const info = await closeOpenRequest(request, "focus", "CANCELLED");
  void sendPushToRole(info.householdId, "partner", {
    type: "request_cancelled",
    title: "Request cancelled",
    body: `${info.focusName} cancelled their request for ${info.appLabel}.`,
  });
  return { ok: true, serverTime: info.now };
});

// ---------------------------------------------------------------------------------------------
// Device sync: clock, protection heartbeat, push tokens, usage summaries
// ---------------------------------------------------------------------------------------------

export const syncClock = onCall(async (request) => {
  uidOf(request);
  return { serverTime: Date.now() };
});

export const heartbeat = onCall(async (request) => {
  const uid = uidOf(request);
  const data = asRecord(request.data);
  const hid = requiredText(data.householdId, "Household", 128);
  const household = await requireHousehold(hid, uid);
  requireRole(household, uid, "focus");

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
  const batch = db.batch();
  const hRef = householdRef(hid);
  batch.set(
    hRef.collection("devices").doc(deviceId),
    {
      role: "focus",
      householdId: hid,
      deviceId,
      deviceLabel,
      appVersion,
      health,
      lastSeenAt: now,
      updatedAt: now,
    },
    { merge: true },
  );
  if (household.focusDeviceId !== deviceId) {
    batch.update(hRef, { focusDeviceId: deviceId, updatedAt: now });
  }
  if (fcmToken) {
    batch.set(
      tokenRef(hid, deviceId),
      { uid, role: "focus", token: fcmToken, updatedAt: now },
      { merge: true },
    );
  }
  await batch.commit();
  return { ok: true, serverTime: now };
});

export const registerDevice = onCall(async (request) => {
  const uid = uidOf(request);
  const data = asRecord(request.data);
  const hid = requiredText(data.householdId, "Household", 128);
  const household = await requireHousehold(hid, uid);
  const role: Role = household.focusUid === uid ? "focus" : "partner";
  const deviceId = requiredText(data.deviceId, "Device", 128);
  const fcmToken = requiredText(data.fcmToken, "Push token", 4096);
  const now = Date.now();
  await tokenRef(hid, deviceId).set({ uid, role, token: fcmToken, updatedAt: now }, { merge: true });
  return { ok: true, role, serverTime: now };
});

export const syncUsage = onCall(async (request) => {
  const uid = uidOf(request);
  const data = asRecord(request.data);
  const hid = requiredText(data.householdId, "Household", 128);
  const household = await requireHousehold(hid, uid);
  requireRole(household, uid, "focus");

  const now = Date.now();
  const timezone = household.timezone ?? "UTC";
  const dayKey = requiredText(data.dayKey, "Day", 10);
  // Allow today and the two preceding calendar days so a midnight rollover on any
  // timezone/DST boundary never drops the last snapshot of the previous day.
  const allowedDays = new Set([
    dayKeyFor(now, timezone),
    dayKeyFor(now - 24 * 60 * 60 * 1000, timezone),
    dayKeyFor(now - 48 * 60 * 60 * 1000, timezone),
  ]);
  if (!allowedDays.has(dayKey)) {
    throw new HttpsError("invalid-argument", "Usage can only be synced for recent days in the household timezone.");
  }

  const rawApps = asRecord(data.apps);
  const entries = Object.entries(rawApps);
  if (entries.length > 80) throw new HttpsError("invalid-argument", "Too many apps in one usage summary.");
  const apps: Record<string, number> = {};
  for (const [pkg, value] of entries) {
    if (!PACKAGE_RE.test(pkg)) continue;
    if (typeof value !== "number" || !Number.isFinite(value) || value < 0 || value > 86_400_000) continue;
    apps[pkg] = Math.floor(value);
  }

  await householdRef(hid).collection("usage").doc(dayKey).set(
    {
      dayKey,
      apps,
      updatedAt: now,
      focusUid: uid,
    },
    { merge: true },
  );
  return { ok: true, serverTime: now };
});
