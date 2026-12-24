/**
 * End-to-end backend test against LOCAL Firebase emulators.
 *
 * Start emulators from the repo root in another terminal:
 *   firebase emulators:start --only auth,firestore,functions --project demo-antidoom
 * Then run:
 *   cd functions && npm run test:e2e
 *
 * It exercises role checks, code secrecy, single-use/regeneration, attempt limits,
 * remote grants, denials, usage sync, heartbeat, invite consumption and Firestore rules.
 * No production project is touched.
 */
import assert from "node:assert/strict";

const PROJECT = process.env.GCLOUD_PROJECT || "demo-antidoom";
const REGION = "asia-south1";
const AUTH = "http://127.0.0.1:9099";
const FUNCTIONS = `http://127.0.0.1:5001/${PROJECT}/${REGION}`;
const FIRESTORE = `http://127.0.0.1:8080/v1/projects/${PROJECT}/databases/(default)/documents`;
const PACKAGE = "com.google.android.deskclock";
const TZ = "Asia/Kolkata";

let checks = 0;

function pass(label) {
  checks += 1;
  console.log(`  ok  ${label}`);
}

async function signUp(label) {
  const email = `${label}.${Date.now()}.${Math.floor(Math.random() * 1e6)}@example.test`;
  const res = await fetch(`${AUTH}/identitytoolkit.googleapis.com/v1/accounts:signUp?key=demo-api-key`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ email, password: "Password123!", returnSecureToken: true }),
  });
  const json = await res.json();
  assert(res.ok && json.idToken, `signUp failed: ${JSON.stringify(json)}`);
  return { email, token: json.idToken, uid: json.localId };
}

async function callable(name, token, data) {
  const res = await fetch(`${FUNCTIONS}/${name}`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    body: JSON.stringify({ data }),
  });
  let json = {};
  try {
    json = await res.json();
  } catch {
    // leave empty
  }
  const message =
    json?.error?.message ??
    (typeof json?.error?.status === "string" ? json.error.status : "") ??
    JSON.stringify(json);
  return { ok: res.ok && !json.error, status: res.status, result: json.result, error: json.error, message: String(message), raw: json };
}

async function ok(promise, label) {
  const response = await promise;
  assert(response.ok, `${label} expected success but got HTTP ${response.status}: ${response.message} ${JSON.stringify(response.raw)}`);
  pass(label);
  return response.result;
}

async function fails(responsePromise, label, pattern) {
  const response = await responsePromise;
  assert(!response.ok, `${label} expected an error but succeeded: ${JSON.stringify(response.raw)}`);
  assert(pattern.test(response.message), `${label} unexpected error message: ${response.message}`);
  pass(label);
}

async function fsGet(path, token, owner = false) {
  const headers = owner ? { Authorization: "Bearer owner" } : token ? { Authorization: `Bearer ${token}` } : {};
  const res = await fetch(`${FIRESTORE}/${path}`, { headers });
  const text = await res.text();
  let json = {};
  try {
    json = JSON.parse(text);
  } catch {
    // ignore
  }
  return { status: res.status, ok: res.ok, json, text };
}

async function fsPatch(path, token, body) {
  const res = await fetch(`${FIRESTORE}/${path}`, {
    method: "PATCH",
    headers: {
      Authorization: `Bearer ${token}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify(body),
  });
  return { status: res.status, ok: res.ok };
}

function fieldsOf(docJson) {
  return docJson?.fields ?? {};
}

function str(docJson, field) {
  return fieldsOf(docJson)[field]?.stringValue;
}

function int(docJson, field) {
  return fieldsOf(docJson)[field]?.integerValue;
}

function bool(docJson, field) {
  return fieldsOf(docJson)[field]?.booleanValue;
}

function dayKeyIn(timeZone, nowMs = Date.now()) {
  const parts = new Intl.DateTimeFormat("en-US", {
    timeZone,
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
  }).formatToParts(new Date(nowMs));
  const get = (type) => parts.find((part) => part.type === type)?.value ?? "";
  return `${get("year")}-${get("month")}-${get("day")}`;
}

async function main() {
  console.log(`\nAntiDoomscroller backend E2E against ${PROJECT} emulators`);
  const focus = await signUp("focus");
  const partner = await signUp("partner");
  const outsider = await signUp("outsider");
  console.log("  accounts created");

  // --- Household creation, invites and joins ------------------------------------------------
  await fails(
    callable("createHousehold", null, { role: "focus", displayName: "Maya", timezone: TZ }),
    "unauthenticated callable is rejected",
    /sign in|unauthenticated|not authenticated|auth/i,
  );

  const created = await ok(
    callable("createHousehold", focus.token, { role: "focus", displayName: "Maya", timezone: TZ }),
    "focus user creates household",
  );
  const hid = created.householdId;
  const inviteCode = created.inviteCode;
  assert.equal(created.role, "focus");
  assert.match(inviteCode, /^[A-Z0-9]{6}$/);
  pass("invite code is 6 chars and invite TTL is 24h");
  assert.ok(created.expiresAt - created.serverTime > 23.5 * 3600 * 1000);
  assert.ok(created.expiresAt - created.serverTime <= 24 * 3600 * 1000);

  await fails(
    callable("joinHousehold", outsider.token, { inviteCode: "ZZZZZZ", displayName: "Cara" }),
    "unknown invite code is rejected",
    /isn.t valid|not valid|invalid/i,
  );

  const joined = await ok(
    callable("joinHousehold", partner.token, { inviteCode, displayName: "Jordan" }),
    "partner joins with invite code",
  );
  assert.equal(joined.role, "partner");

  await fails(
    callable("joinHousehold", outsider.token, { inviteCode, displayName: "Cara" }),
    "consumed invite code cannot add a third person",
    /isn.t valid|already has two|no longer|not valid/i,
  );

  // --- Limits and role boundaries -----------------------------------------------------------
  await fails(
    callable("proposeApp", partner.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", proposedMinutes: 60 }),
    "partner cannot propose as focus user",
    /focus user/i,
  );

  await ok(
    callable("proposeApp", focus.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", proposedMinutes: 60 }),
    "focus user proposes an app",
  );

  const proposedLimit = await fsGet(`households/${hid}/limits/${PACKAGE}`, focus.token);
  assert.equal(proposedLimit.status, 200);
  assert.equal(int(proposedLimit.json, "dailyLimitMinutes"), "0");
  pass("proposed limit is inert (0 minutes) until the partner sets it");

  await fails(
    callable("setLimit", focus.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", dailyLimitMinutes: 5 }),
    "focus user cannot set their own cap",
    /partner/i,
  );

  await ok(
    callable("setLimit", partner.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", dailyLimitMinutes: 5 }),
    "partner sets a 5 minute cap",
  );

  await fails(
    callable("removeLimit", focus.token, { householdId: hid, packageName: PACKAGE }),
    "focus user cannot remove an active cap",
    /partner/i,
  );

  await fails(
    callable("removeProposedApp", focus.token, { householdId: hid, packageName: PACKAGE }),
    "focus user cannot remove an active cap via proposal delete",
    /partner/i,
  );

  // --- Firestore rules: read and write enforcement -----------------------------------------
  assert.equal((await fsGet(`households/${hid}`, focus.token)).status, 200);
  assert.equal((await fsGet(`households/${hid}`, partner.token)).status, 200);
  assert.equal((await fsGet(`households/${hid}`, outsider.token)).status, 403);
  assert.equal((await fsGet(`households/${hid}`, null)).status, 403);
  assert.equal((await fsGet(`households/${hid}/limits/${PACKAGE}`, focus.token)).status, 200);
  assert.equal((await fsGet(`households/${hid}/limits/${PACKAGE}`, outsider.token)).status, 403);
  assert.equal((await fsGet(`inviteCodes/${inviteCode}`, focus.token)).status, 403);
  pass("household data is member-only; invite index is server-only");

  const directWrite = await fsPatch(`households/${hid}/limits/${PACKAGE}`, focus.token, {
    fields: { dailyLimitMinutes: { integerValue: "600" } },
  });
  assert.equal(directWrite.status, 403);
  const stillFive = await fsGet(`households/${hid}/limits/${PACKAGE}`, "owner", true);
  assert.equal(int(stillFive.json, "dailyLimitMinutes"), "5");
  pass("client cannot overwrite a limit directly");

  // --- Unlock request, code secrecy, regeneration, single use --------------------------------
  await fails(
    callable("requestUnlock", partner.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", requestedMinutes: 15, note: "" }),
    "partner cannot request unlock as focus user",
    /focus user/i,
  );

  const req1 = await ok(
    callable("requestUnlock", focus.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", requestedMinutes: 15, note: "Need an alarm" }),
    "focus user requests +15 min",
  );
  const rid1 = req1.requestId;

  const dup = await ok(
    callable("requestUnlock", focus.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", requestedMinutes: 15, note: "" }),
    "second request while one is open is deduplicated",
  );
  assert.equal(dup.requestId, rid1);
  assert.equal(dup.alreadyOpen, true);

  await fails(
    callable("issueCode", focus.token, { householdId: hid, requestId: rid1, grantMinutes: 5 }),
    "focus user cannot issue a code",
    /partner/i,
  );
  await fails(
    callable("redeemCode", partner.token, { householdId: hid, requestId: rid1, code: "123456" }),
    "partner cannot redeem as focus user",
    /focus user/i,
  );
  await fails(
    callable("remoteGrant", focus.token, { householdId: hid, requestId: rid1, grantMinutes: 5 }),
    "focus user cannot remote-grant themselves time",
    /partner/i,
  );

  const issued1 = await ok(
    callable("issueCode", partner.token, { householdId: hid, requestId: rid1, grantMinutes: 15 }),
    "partner issues a 6-digit code",
  );
  assert.match(issued1.code, /^\d{6}$/);
  assert.equal(issued1.grantMinutes, 15);
  const ttl = issued1.expiresAt - issued1.serverTime;
  assert.ok(ttl >= 299_000 && ttl <= 301_000, `code TTL should be ~5 min, got ${ttl}`);
  pass("code is 6 digits with a 5 minute TTL");

  const requestDoc = await fsGet(`households/${hid}/unlockRequests/${rid1}`, focus.token);
  assert.equal(requestDoc.status, 200);
  assert.equal(str(requestDoc.json, "status"), "CODE_ISSUED");
  assert.equal(requestDoc.text.includes(issued1.code), false);
  assert.equal("code" in fieldsOf(requestDoc.json), false);
  assert.equal("codeHash" in fieldsOf(requestDoc.json), false);
  pass("request document is readable by the focus user but carries no code material");

  const secretDoc = await fsGet(`households/${hid}/privateCodes/${rid1}`, "owner", true);
  assert.equal(secretDoc.status, 200);
  assert.equal("codeHash" in fieldsOf(secretDoc.json), true);
  assert.equal(secretDoc.text.includes(issued1.code), false);
  assert.equal((await fsGet(`households/${hid}/privateCodes/${rid1}`, focus.token)).status, 403);
  assert.equal((await fsGet(`households/${hid}/privateCodes/${rid1}`, partner.token)).status, 403);
  assert.equal((await fsGet(`households/${hid}/openRequests/${PACKAGE}`, focus.token)).status, 403);
  pass("code hash is server-only and never contains plaintext");

  let wrongCode = issued1.code === "000000" ? "111111" : "000000";
  await fails(
    callable("redeemCode", focus.token, { householdId: hid, requestId: rid1, code: wrongCode }),
    "wrong code is rejected with attempts remaining",
    /Incorrect code\. 4 attempt[s]? left\./,
  );

  // Regenerate if the random generator repeats by chance; a fresh code must invalidate the old.
  let issued2 = null;
  for (let i = 0; i < 5; i += 1) {
    const candidate = await ok(
      callable("issueCode", partner.token, { householdId: hid, requestId: rid1, grantMinutes: 30 }),
      `partner regenerates the code as +30 min (attempt ${i + 1})`,
    );
    if (candidate.code !== issued1.code) {
      issued2 = candidate;
      break;
    }
  }
  assert.ok(issued2, "could not draw a different random code in five attempts");
  await fails(
    callable("redeemCode", focus.token, { householdId: hid, requestId: rid1, code: issued1.code }),
    "previously issued code is invalid after regeneration",
    /Incorrect code\. 4 attempts left\./,
  );

  const redeemed = await ok(
    callable("redeemCode", focus.token, { householdId: hid, requestId: rid1, code: issued2.code }),
    "focus user redeems the current code",
  );
  assert.equal(redeemed.grantMinutes, 30);
  assert.equal(redeemed.source, "code");
  assert.equal(redeemed.dayKey, dayKeyIn(TZ));
  pass("grant uses the household timezone day key and the final partner amount");
  assert.equal((await fsGet(`households/${hid}/privateCodes/${rid1}`, "owner", true)).status, 404);
  assert.equal((await fsGet(`households/${hid}/openRequests/${PACKAGE}`, "owner", true)).status, 404);
  pass("secret and open-request pointer are removed after redemption");

  const grantDoc = await fsGet(`households/${hid}/grants/${redeemed.grantId}`, focus.token);
  assert.equal(grantDoc.status, 200);
  assert.equal(int(grantDoc.json, "grantMinutes"), "30");
  assert.equal(str(grantDoc.json, "source"), "code");
  assert.equal((await fsGet(`households/${hid}/grants/${redeemed.grantId}`, outsider.token)).status, 403);

  await fails(
    callable("redeemCode", focus.token, { householdId: hid, requestId: rid1, code: issued2.code }),
    "redeemed code cannot be replayed",
    /already been unlocked/i,
  );

  const requestAfter = await fsGet(`households/${hid}/unlockRequests/${rid1}`, partner.token);
  assert.equal(str(requestAfter.json, "status"), "REDEEMED");
  assert.equal(str(requestAfter.json, "redemptionMethod"), "code");
  pass("request is marked redeemed with method=code");

  // --- Remote unlock (request-driven and proactive) -----------------------------------------
  const req2 = await ok(
    callable("requestUnlock", focus.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", requestedMinutes: 5, note: "Remote please" }),
    "focus user opens a fresh request",
  );
  assert.notEqual(req2.requestId, rid1);
  const issued3 = await ok(
    callable("issueCode", partner.token, { householdId: hid, requestId: req2.requestId, grantMinutes: 5 }),
    "partner issues a code before switching to remote unlock",
  );
  const remote = await ok(
    callable("remoteGrant", partner.token, { householdId: hid, requestId: req2.requestId, grantMinutes: 60 }),
    "partner remotely unlocks the open request for +60 min",
  );
  assert.equal(remote.source, "remote");
  assert.equal(remote.grantMinutes, 60);
  assert.equal(remote.requestId, req2.requestId);
  assert.equal((await fsGet(`households/${hid}/privateCodes/${req2.requestId}`, "owner", true)).status, 404);
  pass("remote unlock destroys the unused code");
  assert.equal((await fsGet(`households/${hid}/openRequests/${PACKAGE}`, "owner", true)).status, 404);
  const req2Doc = await fsGet(`households/${hid}/unlockRequests/${req2.requestId}`, focus.token);
  assert.equal(str(req2Doc.json, "status"), "REDEEMED");
  assert.equal(str(req2Doc.json, "redemptionMethod"), "remote");
  pass("request is marked redeemed with method=remote; no focus code input needed");
  await fails(
    callable("redeemCode", focus.token, { householdId: hid, requestId: req2.requestId, code: issued3.code }),
    "old code from a remotely unlocked request cannot be redeemed",
    /already been unlocked/i,
  );

  const proactive = await ok(
    callable("remoteGrant", partner.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", grantMinutes: -1 }),
    "partner proactively remote-unlocks for the rest of today",
  );
  assert.equal(proactive.grantMinutes, -1);
  assert.equal(proactive.source, "remote");
  assert.equal(proactive.requestId, null);
  assert.equal(str(await fsGet(`households/${hid}/grants/${proactive.grantId}`, focus.token).then((r) => r.json), "source"), "remote");
  pass("proactive remote grant has no request and source=remote");

  await fails(
    callable("remoteGrant", partner.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", grantMinutes: 7 }),
    "remote grant only accepts 5/15/30/60/rest-of-day",
    /Choose 5, 15, 30, 60/,
  );
  await fails(
    callable("remoteGrant", partner.token, { householdId: hid, packageName: "com.not.installed", appLabel: "Nope", grantMinutes: 15 }),
    "proactive remote grant needs an active cap",
    /no active daily limit/i,
  );

  // --- Deny, cancel, attempt exhaustion -----------------------------------------------------
  const req3 = await ok(
    callable("requestUnlock", focus.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", requestedMinutes: 5, note: "" }),
    "focus user opens request 3",
  );
  await fails(
    callable("denyRequest", focus.token, { householdId: hid, requestId: req3.requestId }),
    "focus user cannot deny their own request",
    /partner/i,
  );
  await fails(
    callable("cancelRequest", partner.token, { householdId: hid, requestId: req3.requestId }),
    "partner cannot cancel a focus user's request",
    /focus user/i,
  );
  await ok(
    callable("denyRequest", partner.token, { householdId: hid, requestId: req3.requestId }),
    "partner denies the request",
  );
  await fails(
    callable("redeemCode", focus.token, { householdId: hid, requestId: req3.requestId, code: "123456" }),
    "denied request cannot be redeemed",
    /declined/i,
  );

  const req4 = await ok(
    callable("requestUnlock", focus.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", requestedMinutes: 15, note: "" }),
    "focus user opens request 4",
  );
  const issued4 = await ok(
    callable("issueCode", partner.token, { householdId: hid, requestId: req4.requestId, grantMinutes: 15 }),
    "partner issues a code for request 4",
  );
  await ok(
    callable("cancelRequest", focus.token, { householdId: hid, requestId: req4.requestId }),
    "focus user cancels request 4",
  );
  assert.equal((await fsGet(`households/${hid}/privateCodes/${req4.requestId}`, "owner", true)).status, 404);
  pass("cancel destroys the outstanding code");
  await fails(
    callable("redeemCode", focus.token, { householdId: hid, requestId: req4.requestId, code: issued4.code }),
    "cancelled request cannot be redeemed",
    /cancelled/i,
  );

  const req5 = await ok(
    callable("requestUnlock", focus.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", requestedMinutes: 5, note: "" }),
    "focus user opens request 5",
  );
  const issued5 = await ok(
    callable("issueCode", partner.token, { householdId: hid, requestId: req5.requestId, grantMinutes: 5 }),
    "partner issues a code for request 5",
  );
  const badCode = issued5.code === "000000" ? "111111" : "000000";
  const attemptErrors = [/4 attempts left/, /3 attempts left/, /2 attempts left/, /1 attempt left/, /No attempts left/];
  for (let i = 0; i < 5; i += 1) {
    await fails(
      callable("redeemCode", focus.token, { householdId: hid, requestId: req5.requestId, code: badCode }),
      `wrong attempt ${i + 1}/5 counts down`,
      attemptErrors[i],
    );
  }
  assert.equal((await fsGet(`households/${hid}/privateCodes/${req5.requestId}`, "owner", true)).status, 404);
  const req5Doc = await fsGet(`households/${hid}/unlockRequests/${req5.requestId}`, focus.token);
  assert.equal(str(req5Doc.json, "status"), "PENDING");
  pass("five wrong attempts burn the code and return the request to PENDING");
  const issued5b = await ok(
    callable("issueCode", partner.token, { householdId: hid, requestId: req5.requestId, grantMinutes: 5 }),
    "partner can issue a fresh code after attempts were exhausted",
  );
  const redeemed5 = await ok(
    callable("redeemCode", focus.token, { householdId: hid, requestId: req5.requestId, code: issued5b.code }),
    "focus user redeems the fresh code",
  );
  assert.equal(redeemed5.grantMinutes, 5);

  // --- Sync: usage, heartbeat, clock -------------------------------------------------------
  const todayKey = dayKeyIn(TZ);
  await fails(
    callable("syncUsage", partner.token, { householdId: hid, dayKey: todayKey, apps: { [PACKAGE]: 120000 } }),
    "partner cannot push focus usage",
    /focus user/i,
  );
  await ok(
    callable("syncUsage", focus.token, { householdId: hid, dayKey: todayKey, apps: { [PACKAGE]: 120000, "bad package!": 999 } }),
    "focus user syncs today's usage (invalid app keys are dropped)",
  );
  const usageDoc = await fsGet(`households/${hid}/usage/${todayKey}`, partner.token);
  assert.equal(usageDoc.status, 200);
  const usageApps = fieldsOf(usageDoc.json).apps?.mapValue?.fields ?? {};
  assert.equal(usageApps[PACKAGE]?.integerValue, "120000");
  assert.equal("bad package!" in usageApps, false);
  pass("usage snapshot is member-readable and sanitized");
  const invalidDay = await fsGet(`households/${hid}/usage/2020-01-01`, partner.token);
  assert.equal(invalidDay.status, 404);
  await fails(
    callable("syncUsage", focus.token, { householdId: hid, dayKey: "2020-01-01", apps: { [PACKAGE]: 120000 } }),
    "usage for an old day is rejected",
    /recent days/i,
  );

  const hb = await ok(
    callable("heartbeat", focus.token, {
      householdId: hid,
      deviceId: "focus-device-1",
      deviceLabel: "Pixel Test",
      appVersion: "0.1.0",
      fcmToken: "",
      health: {
        accessibilityEnabled: true,
        usageAccess: true,
        notificationsEnabled: true,
        batteryExempt: false,
        isDeviceOwner: false,
        engine: "overlay",
      },
    }),
    "focus heartbeat is stored",
  );
  assert.equal(typeof hb.serverTime, "number");
  await fails(
    callable("heartbeat", partner.token, {
      householdId: hid,
      deviceId: "partner-device-1",
      deviceLabel: "Partner Test",
      appVersion: "0.1.0",
      fcmToken: "",
      health: {},
    }),
    "partner cannot write focus health",
    /focus user/i,
  );
  const devDoc = await fsGet(`households/${hid}/devices/focus-device-1`, partner.token);
  assert.equal(devDoc.status, 200);
  assert.equal(str(devDoc.json, "role"), "focus");
  assert.equal(fieldsOf(devDoc.json).health?.mapValue?.fields?.accessibilityEnabled?.booleanValue, true);
  assert.equal(fieldsOf(await fsGet(`households/${hid}`, partner.token).then((r) => r.json)).focusDeviceId?.stringValue, "focus-device-1");
  pass("partner can read protection health; focusDeviceId is linked on the household");

  await fails(callable("syncClock", null, {}), "syncClock needs authentication", /sign in|unauthenticated|not authenticated|auth/i);
  const clockResult = await ok(callable("syncClock", outsider.token, {}), "syncClock returns server time");
  assert.equal(typeof clockResult.serverTime, "number");
  await fails(
    callable("rotateInvite", focus.token, { householdId: hid }),
    "rotateInvite is refused once both people joined",
    /already joined/i,
  );

  // --- Push token registration (last: fake tokens would make FCM attempts on future pushes) --
  const regPartner = await ok(
    callable("registerDevice", partner.token, { householdId: hid, fcmToken: "fake-partner-token", deviceId: "partner-device-1" }),
    "partner registers a push token",
  );
  assert.equal(regPartner.role, "partner");
  const regFocus = await ok(
    callable("registerDevice", focus.token, { householdId: hid, fcmToken: "fake-focus-token", deviceId: "focus-device-1" }),
    "focus user registers a push token",
  );
  assert.equal(regFocus.role, "focus");
  assert.equal((await fsGet(`households/${hid}/privateTokens/partner-device-1`, focus.token)).status, 403);
  assert.equal((await fsGet(`households/${hid}/privateTokens/partner-device-1`, "owner", true)).status, 200);
  pass("FCM tokens are stored server-only");

  console.log(`\nAll ${checks} backend checks passed.\n`);
}

main().catch((error) => {
  console.error("\nFAILED:", error.message);
  if (error.stack) console.error(error.stack.split("\n").slice(1, 5).join("\n"));
  process.exit(1);
});
