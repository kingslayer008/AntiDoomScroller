/**
 * Live end-to-end test for the Cloudflare Worker backend.
 *
 * It invokes the Worker's fetch handler directly (no Wrangler/server needed), but uses the
 * REAL Firebase project for Auth tokens, Firestore and service-account REST access. Requires
 * local (gitignored) worker/.dev.vars and app/google-services.json. Test accounts and documents
 * created here are deleted in the finally block.
 *
 * Run: cd worker && npm run test:e2e
 */
import { handleRequest } from "../src/app.ts";
import { deleteDoc, getDoc, listDocs } from "../src/firebase.ts";
import { deleteTestUser, loadTestEnv, signUpTestUser } from "./env.mjs";

const { env, apiKey } = loadTestEnv();
const workerUrl = (process.env.WORKER_URL || "").replace(/\/$/, "");
const useRemote = Boolean(workerUrl);
let checks = 0;
const background = [];
const ctx = { waitUntil(promise) { background.push(promise); } };

async function flushBackground() {
  if (useRemote) return;
  while (background.length) {
    const tasks = background.splice(0);
    await Promise.allSettled(tasks);
  }
}

function pass(label) {
  checks += 1;
  console.log(`  ok  ${label}`);
}

async function call(name, token, data) {
  const headers = { "Content-Type": "application/json" };
  if (token) headers.Authorization = `Bearer ${token}`;
  const res = useRemote
    ? await fetch(`${workerUrl}/v1/${name}`, { method: "POST", headers, body: JSON.stringify({ data }) })
    : await handleRequest(
        new Request(`https://worker.test/v1/${name}`, { method: "POST", headers, body: JSON.stringify({ data }) }),
        env,
        ctx,
      );
  let json = {};
  try {
    json = await res.json();
  } catch {
    // ignore
  }
  const message = json?.error?.message ?? JSON.stringify(json);
  return { ok: res.ok && !json.error, status: res.status, result: json.result, error: json.error, message: String(message) };
}

async function ok(promise, label) {
  const response = await promise;
  if (!response.ok) {
    throw new Error(`${label} expected success but got HTTP ${response.status}: ${response.message}`);
  }
  pass(label);
  return response.result;
}

async function fails(promise, label, pattern) {
  const response = await promise;
  if (response.ok) throw new Error(`${label} expected an error but succeeded: ${JSON.stringify(response.result)}`);
  if (!pattern.test(response.message)) {
    throw new Error(`${label} unexpected error message: ${response.message}`);
  }
  pass(label);
}

function dayKeyIn(timeZone, nowMs = Date.now()) {
  const parts = new Intl.DateTimeFormat("en-US", { timeZone, year: "numeric", month: "2-digit", day: "2-digit" }).formatToParts(
    new Date(nowMs),
  );
  const get = (type) => parts.find((part) => part.type === type)?.value ?? "";
  return `${get("year")}-${get("month")}-${get("day")}`;
}

const PACKAGE = "com.google.android.deskclock";
const TZ = "Asia/Kolkata";

const users = { focus: null, partner: null, outsider: null };
let hid = null;
const inviteCodes = [];
const errors = [];

async function cleanup() {
  await flushBackground();
  if (hid) {
    for (const sub of ["limits", "unlockRequests", "grants", "usage", "devices", "privateCodes", "privateTokens", "openRequests"]) {
      try {
        for (const doc of await listDocs(env, `households/${hid}/${sub}`)) {
          await deleteDoc(env, `households/${hid}/${sub}/${doc.id}`);
        }
      } catch {
        // best effort cleanup
      }
    }
    try {
      await deleteDoc(env, `households/${hid}`);
    } catch {
      // ignore
    }
  }
  for (const code of inviteCodes) {
    try {
      await deleteDoc(env, `inviteCodes/${code}`);
    } catch {
      // ignore
    }
  }
  for (const user of Object.values(users)) {
    if (!user) continue;
    for (const path of [`_userHouseholds/${user.uid}`, `_rateLimits/${user.uid}`]) {
      try {
        await deleteDoc(env, path);
      } catch {
        // ignore
      }
    }
    await deleteTestUser(apiKey, user.token);
  }
}

async function main() {
  console.log(`\nAntiDoomscroller Cloudflare Worker E2E against ${env.FIREBASE_PROJECT_ID}${useRemote ? ` via ${workerUrl}` : " (in-process handler)"}`);

  const health = useRemote ? await fetch(`${workerUrl}/health`) : await handleRequest(new Request("https://worker.test/health"), env, ctx);
  if (health.status !== 200) throw new Error(`health failed HTTP ${health.status}`);
  pass("health endpoint responds");

  users.focus = await signUpTestUser(apiKey, "focus");
  users.partner = await signUpTestUser(apiKey, "partner");
  users.outsider = await signUpTestUser(apiKey, "outsider");
  const focus = users.focus;
  const partner = users.partner;
  const outsider = users.outsider;
  console.log("  real Firebase Auth test accounts created");

  // --- Household creation, invites and joins ------------------------------------------------
  await fails(
    (async () => {
      const res = useRemote
        ? await fetch(`${workerUrl}/v1/createHousehold`, {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ data: { role: "focus", displayName: "Maya", timezone: TZ } }),
          })
        : await handleRequest(
            new Request("https://worker.test/v1/createHousehold", {
              method: "POST",
              headers: { "Content-Type": "application/json" },
              body: JSON.stringify({ data: { role: "focus", displayName: "Maya", timezone: TZ } }),
            }),
            env,
            ctx,
          );
      const json = await res.json();
      return { ok: res.ok, status: res.status, message: json?.error?.message ?? "" };
    })(),
    "unauthenticated callable is rejected",
    /Sign in first/i,
  );

  const created = await ok(
    call("createHousehold", focus.token, { role: "focus", displayName: "Maya", timezone: TZ }),
    "focus user creates household",
  );
  hid = created.householdId;
  inviteCodes.push(created.inviteCode);
  if (!/^[A-Z0-9]{6}$/.test(created.inviteCode)) throw new Error("invite code format wrong");
  if (!(created.expiresAt - created.serverTime > 23.5 * 3600 * 1000)) throw new Error("invite TTL wrong");
  pass("invite code is 6 chars with ~24h TTL");

  await fails(
    call("joinHousehold", outsider.token, { inviteCode: "ZZZZZZ", displayName: "Cara" }),
    "unknown invite code is rejected",
    /isn't valid/i,
  );
  const joined = await ok(
    call("joinHousehold", partner.token, { inviteCode: created.inviteCode, displayName: "Jordan" }),
    "partner joins with invite code",
  );
  if (joined.role !== "partner") throw new Error("joined role should be partner");
  pass("joiner gets the partner role");
  await fails(
    call("joinHousehold", outsider.token, { inviteCode: created.inviteCode, displayName: "Cara" }),
    "consumed invite code cannot add a third person",
    /isn't valid|already has two/i,
  );

  // --- Limits and role boundaries -----------------------------------------------------------
  await fails(
    call("proposeApp", partner.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", proposedMinutes: 60 }),
    "partner cannot propose as focus user",
    /Only the focus user/i,
  );
  await ok(
    call("proposeApp", focus.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", proposedMinutes: 60 }),
    "focus user proposes an app",
  );
  const proposed = await getDoc(env, `households/${hid}/limits/${PACKAGE}`);
  if (!proposed.exists || Number(proposed.data.dailyLimitMinutes) !== 0) throw new Error("proposed limit should be inert");
  pass("proposed limit is inert (0 min) until partner sets it");
  await fails(
    call("setLimit", focus.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", dailyLimitMinutes: 5 }),
    "focus user cannot set their own cap",
    /Only the accountability partner/i,
  );
  await ok(
    call("setLimit", partner.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", dailyLimitMinutes: 5 }),
    "partner sets a 5 minute cap",
  );
  await fails(
    call("removeLimit", focus.token, { householdId: hid, packageName: PACKAGE }),
    "focus user cannot remove an active cap",
    /Only the accountability partner/i,
  );
  await fails(
    call("removeProposedApp", focus.token, { householdId: hid, packageName: PACKAGE }),
    "focus user cannot remove an active cap via proposal delete",
    /Only your partner/i,
  );

  // --- Unlock request, code secrecy, regeneration, single use --------------------------------
  await fails(
    call("requestUnlock", partner.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", requestedMinutes: 15, note: "" }),
    "partner cannot request unlock as focus user",
    /Only the focus user/i,
  );
  const req1 = await ok(
    call("requestUnlock", focus.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", requestedMinutes: 15, note: "Need an alarm" }),
    "focus user requests +15 min",
  );
  const rid1 = req1.requestId;
  const dup = await ok(
    call("requestUnlock", focus.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", requestedMinutes: 15, note: "" }),
    "second request while one is open is deduplicated",
  );
  if (dup.requestId !== rid1 || dup.alreadyOpen !== true) throw new Error("dedupe failed");
  pass("open-request pointer deduplicates per app");

  await fails(
    call("issueCode", focus.token, { householdId: hid, requestId: rid1, grantMinutes: 5 }),
    "focus user cannot issue a code",
    /Only the accountability partner/i,
  );
  await fails(
    call("redeemCode", partner.token, { householdId: hid, requestId: rid1, code: "123456" }),
    "partner cannot redeem as focus user",
    /Only the focus user/i,
  );
  await fails(
    call("remoteGrant", focus.token, { householdId: hid, requestId: rid1, grantMinutes: 5 }),
    "focus user cannot remote-grant themselves time",
    /Only the accountability partner/i,
  );

  const issued1 = await ok(
    call("issueCode", partner.token, { householdId: hid, requestId: rid1, grantMinutes: 15 }),
    "partner issues a 6-digit code",
  );
  if (!/^\d{6}$/.test(issued1.code)) throw new Error("code should be 6 digits");
  const ttl = issued1.expiresAt - issued1.serverTime;
  if (!(ttl >= 299_000 && ttl <= 301_000)) throw new Error(`code TTL wrong: ${ttl}`);
  pass("code TTL is 5 minutes");

  const reqDoc = await getDoc(env, `households/${hid}/unlockRequests/${rid1}`);
  const reqDocJson = JSON.stringify(reqDoc.data);
  if (reqDoc.data.status !== "CODE_ISSUED" || reqDocJson.includes(issued1.code) || "code" in reqDoc.data || "codeHash" in reqDoc.data) {
    throw new Error("request document leaks or mishandles code material");
  }
  pass("request document carries no code material");
  const secretDoc = await getDoc(env, `households/${hid}/privateCodes/${rid1}`);
  const secretJson = JSON.stringify(secretDoc.data);
  if (!secretDoc.exists || typeof secretDoc.data.codeHash !== "string" || secretJson.includes(issued1.code)) {
    throw new Error("secret document missing hash or leaks plaintext");
  }
  pass("secret document stores a hash only, never plaintext");

  let wrongCode = issued1.code === "000000" ? "111111" : "000000";
  await fails(
    call("redeemCode", focus.token, { householdId: hid, requestId: rid1, code: wrongCode }),
    "wrong code is rejected with attempts remaining",
    /Incorrect code\. 4 attempts? left\./,
  );
  let issued2 = null;
  for (let i = 0; i < 5; i += 1) {
    const candidate = await ok(
      call("issueCode", partner.token, { householdId: hid, requestId: rid1, grantMinutes: 30 }),
      `partner regenerates the code as +30 min (attempt ${i + 1})`,
    );
    if (candidate.code !== issued1.code) {
      issued2 = candidate;
      break;
    }
  }
  if (!issued2) throw new Error("could not draw a different code");
  await fails(
    call("redeemCode", focus.token, { householdId: hid, requestId: rid1, code: issued1.code }),
    "previously issued code is invalid after regeneration",
    /Incorrect code\. 4 attempts left\./,
  );
  const oldSecret = await getDoc(env, `households/${hid}/privateCodes/${rid1}`);
  if (!oldSecret.exists) throw new Error("secret should still exist after a failed attempt");
  pass("regeneration overwrote the stored hash with a fresh secret");

  const redeemed = await ok(
    call("redeemCode", focus.token, { householdId: hid, requestId: rid1, code: issued2.code }),
    "focus user redeems the current code",
  );
  if (redeemed.grantMinutes !== 30 || redeemed.source !== "code") throw new Error("redemption amount/source wrong");
  if (redeemed.dayKey !== dayKeyIn(TZ)) throw new Error(`day key wrong: ${redeemed.dayKey}`);
  pass("grant uses the household timezone day key and final partner amount");
  if ((await getDoc(env, `households/${hid}/privateCodes/${rid1}`)).exists) throw new Error("secret not deleted");
  if ((await getDoc(env, `households/${hid}/openRequests/${PACKAGE}`)).exists) throw new Error("pointer not deleted");
  pass("secret and open-request pointer are removed after redemption");
  const grantDoc = await getDoc(env, `households/${hid}/grants/${redeemed.grantId}`);
  if (!grantDoc.exists || Number(grantDoc.data.grantMinutes) !== 30 || grantDoc.data.source !== "code") {
    throw new Error("grant document mismatch");
  }
  pass("grant document is stored and readable");
  await fails(
    call("redeemCode", focus.token, { householdId: hid, requestId: rid1, code: issued2.code }),
    "redeemed code cannot be replayed",
    /already been unlocked/i,
  );
  const reqAfter = await getDoc(env, `households/${hid}/unlockRequests/${rid1}`);
  if (reqAfter.data.status !== "REDEEMED" || reqAfter.data.redemptionMethod !== "code") throw new Error("request not marked redeemed");
  pass("request is marked redeemed with method=code");

  // --- Remote unlock (request-driven and proactive) -----------------------------------------
  const req2 = await ok(
    call("requestUnlock", focus.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", requestedMinutes: 5, note: "Remote please" }),
    "focus user opens a fresh request",
  );
  if (req2.requestId === rid1) throw new Error("new request should have a new id");
  await ok(
    call("issueCode", partner.token, { householdId: hid, requestId: req2.requestId, grantMinutes: 5 }),
    "partner issues a code before switching to remote unlock",
  );
  const remote = await ok(
    call("remoteGrant", partner.token, { householdId: hid, requestId: req2.requestId, grantMinutes: 60 }),
    "partner remotely unlocks the open request for +60 min",
  );
  if (remote.source !== "remote" || remote.grantMinutes !== 60 || remote.requestId !== req2.requestId) throw new Error("remote grant mismatch");
  if ((await getDoc(env, `households/${hid}/privateCodes/${req2.requestId}`)).exists) throw new Error("remote unlock did not delete code");
  if ((await getDoc(env, `households/${hid}/openRequests/${PACKAGE}`)).exists) throw new Error("remote unlock did not delete pointer");
  pass("remote unlock destroys the unused code and pointer");
  const req2Doc = await getDoc(env, `households/${hid}/unlockRequests/${req2.requestId}`);
  if (req2Doc.data.status !== "REDEEMED" || req2Doc.data.redemptionMethod !== "remote") throw new Error("request not marked remote redeemed");
  pass("request is marked redeemed with method=remote");

  const proactive = await ok(
    call("remoteGrant", partner.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", grantMinutes: -1 }),
    "partner proactively remote-unlocks for the rest of today",
  );
  if (proactive.grantMinutes !== -1 || proactive.source !== "remote" || proactive.requestId !== null) throw new Error("proactive grant mismatch");
  pass("proactive remote grant has no request and source=remote");
  await fails(
    call("remoteGrant", partner.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", grantMinutes: 7 }),
    "remote grant only accepts 5/15/30/60/rest-of-day",
    /Choose 5, 15, 30, 60/,
  );
  await fails(
    call("remoteGrant", partner.token, { householdId: hid, packageName: "com.not.installed", appLabel: "Nope", grantMinutes: 15 }),
    "proactive remote grant needs an active cap",
    /no active daily limit/i,
  );

  // --- Deny, cancel, attempts exhaustion -----------------------------------------------------
  const req3 = await ok(
    call("requestUnlock", focus.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", requestedMinutes: 5, note: "" }),
    "focus user opens request 3",
  );
  await fails(
    call("denyRequest", focus.token, { householdId: hid, requestId: req3.requestId }),
    "focus user cannot deny their own request",
    /Only the accountability partner/i,
  );
  await fails(
    call("cancelRequest", partner.token, { householdId: hid, requestId: req3.requestId }),
    "partner cannot cancel a focus user's request",
    /Only the focus user/i,
  );
  await ok(call("denyRequest", partner.token, { householdId: hid, requestId: req3.requestId }), "partner denies the request");
  await fails(
    call("redeemCode", focus.token, { householdId: hid, requestId: req3.requestId, code: "123456" }),
    "denied request cannot be redeemed",
    /declined/i,
  );

  const req4 = await ok(
    call("requestUnlock", focus.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", requestedMinutes: 15, note: "" }),
    "focus user opens request 4",
  );
  const issued4 = await ok(
    call("issueCode", partner.token, { householdId: hid, requestId: req4.requestId, grantMinutes: 15 }),
    "partner issues a code for request 4",
  );
  await ok(call("cancelRequest", focus.token, { householdId: hid, requestId: req4.requestId }), "focus user cancels request 4");
  if ((await getDoc(env, `households/${hid}/privateCodes/${req4.requestId}`)).exists) throw new Error("cancel did not delete code");
  pass("cancel destroys the outstanding code");
  await fails(
    call("redeemCode", focus.token, { householdId: hid, requestId: req4.requestId, code: issued4.code }),
    "cancelled request cannot be redeemed",
    /cancelled/i,
  );

  const req5 = await ok(
    call("requestUnlock", focus.token, { householdId: hid, packageName: PACKAGE, appLabel: "Clock", requestedMinutes: 5, note: "" }),
    "focus user opens request 5",
  );
  const issued5 = await ok(
    call("issueCode", partner.token, { householdId: hid, requestId: req5.requestId, grantMinutes: 5 }),
    "partner issues a code for request 5",
  );
  const badCode = issued5.code === "000000" ? "111111" : "000000";
  const attemptErrors = [/4 attempts left/, /3 attempts left/, /2 attempts left/, /1 attempt left/, /No attempts left/];
  for (let i = 0; i < 5; i += 1) {
    await fails(
      call("redeemCode", focus.token, { householdId: hid, requestId: req5.requestId, code: badCode }),
      `wrong attempt ${i + 1}/5 counts down`,
      attemptErrors[i],
    );
  }
  if ((await getDoc(env, `households/${hid}/privateCodes/${req5.requestId}`)).exists) throw new Error("code should be burned");
  const req5Doc = await getDoc(env, `households/${hid}/unlockRequests/${req5.requestId}`);
  if (req5Doc.data.status !== "PENDING") throw new Error("request should return to PENDING after 5 attempts");
  pass("five wrong attempts burn the code and return the request to PENDING");
  const issued5b = await ok(
    call("issueCode", partner.token, { householdId: hid, requestId: req5.requestId, grantMinutes: 5 }),
    "partner can issue a fresh code after attempts were exhausted",
  );
  const redeemed5 = await ok(
    call("redeemCode", focus.token, { householdId: hid, requestId: req5.requestId, code: issued5b.code }),
    "focus user redeems the fresh code",
  );
  if (redeemed5.grantMinutes !== 5) throw new Error("fresh redemption amount wrong");
  pass("fresh code after exhaustion redeems correctly");

  // --- Sync: usage, heartbeat, clock --------------------------------------------------------
  const todayKey = dayKeyIn(TZ);
  await fails(
    call("syncUsage", partner.token, { householdId: hid, dayKey: todayKey, apps: { [PACKAGE]: 120000 } }),
    "partner cannot push focus usage",
    /Only the focus user/i,
  );
  await ok(
    call("syncUsage", focus.token, { householdId: hid, dayKey: todayKey, apps: { [PACKAGE]: 120000, "bad package!": 999 } }),
    "focus user syncs today's usage (invalid app keys are dropped)",
  );
  const usageDoc = await getDoc(env, `households/${hid}/usage/${todayKey}`);
  if (!usageDoc.exists || usageDoc.data.apps[PACKAGE] !== 120000 || "bad package!" in usageDoc.data.apps) {
    throw new Error("usage snapshot mismatch");
  }
  pass("usage snapshot is stored and sanitized");
  await fails(
    call("syncUsage", focus.token, { householdId: hid, dayKey: "2020-01-01", apps: { [PACKAGE]: 120000 } }),
    "usage for an old day is rejected",
    /recent days/i,
  );

  const hb = await ok(
    call("heartbeat", focus.token, {
      householdId: hid,
      deviceId: "focus-device-1",
      deviceLabel: "Pixel Test",
      appVersion: "0.2.0",
      fcmToken: "",
      health: { accessibilityEnabled: true, usageAccess: true, notificationsEnabled: true, batteryExempt: false, isDeviceOwner: false, engine: "overlay" },
    }),
    "focus heartbeat is stored",
  );
  if (typeof hb.serverTime !== "number") throw new Error("heartbeat serverTime missing");
  await fails(
    call("heartbeat", partner.token, {
      householdId: hid,
      deviceId: "partner-device-1",
      deviceLabel: "Partner Test",
      appVersion: "0.2.0",
      fcmToken: "",
      health: {},
    }),
    "partner cannot write focus health",
    /Only the focus user/i,
  );
  const devDoc = await getDoc(env, `households/${hid}/devices/focus-device-1`);
  const hDoc = await getDoc(env, `households/${hid}`);
  if (!devDoc.exists || devDoc.data.role !== "focus" || devDoc.data.health?.accessibilityEnabled !== true) throw new Error("device health mismatch");
  if (hDoc.data.focusDeviceId !== "focus-device-1") throw new Error("focusDeviceId not linked");
  pass("protection health is stored and focusDeviceId is linked");

  const clk = await ok(call("syncClock", outsider.token, {}), "syncClock returns server time");
  if (typeof clk.serverTime !== "number") throw new Error("clock serverTime missing");
  await fails(call("rotateInvite", focus.token, { householdId: hid }), "rotateInvite is refused once both people joined", /already joined/i);

  // --- Push token registration (last: fake tokens can trigger FCM attempts) -----------------
  await flushBackground();
  const regPartner = await ok(
    call("registerDevice", partner.token, { householdId: hid, fcmToken: "fake-partner-token", deviceId: "partner-device-1" }),
    "partner registers a push token",
  );
  if (regPartner.role !== "partner") throw new Error("registerDevice partner role wrong");
  const regFocus = await ok(
    call("registerDevice", focus.token, { householdId: hid, fcmToken: "fake-focus-token", deviceId: "focus-device-1" }),
    "focus user registers a push token",
  );
  if (regFocus.role !== "focus") throw new Error("registerDevice focus role wrong");
  const tokenDoc = await getDoc(env, `households/${hid}/privateTokens/partner-device-1`);
  if (!tokenDoc.exists || tokenDoc.data.token !== "fake-partner-token") throw new Error("private token not stored");
  pass("push tokens are stored in the server-only privateTokens collection");
}

try {
  await main();
  console.log(`\nAll ${checks} Worker backend checks passed.`);
} catch (error) {
  errors.push(error);
  console.error("\nFAILED:", error?.message || error);
  if (error?.stack) console.error(error.stack.split("\n").slice(1, 5).join("\n"));
} finally {
  try {
    await cleanup();
    console.log("Test accounts and documents cleaned up.");
  } catch (error) {
    console.error("Cleanup error:", error?.message || error);
    errors.push(error);
  }
}

if (errors.length) process.exit(1);
