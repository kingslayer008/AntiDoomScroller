# AntiDoomscroller

An Android app for daily app limits with a human key holder. The **focus user** picks the apps that distract them; an **accountability partner** sets the daily cap and is the only one who can add more time — by reading out a one-time code shown only on the partner's phone, or by unlocking the app remotely.

**No Firebase Blaze plan and no billing account are required.** Firebase stays on the free **Spark** plan for Authentication, Firestore and Cloud Messaging, while the server-authoritative backend runs on a **Cloudflare Worker** (free plan, no credit card). Cloud Functions are no longer used.

---

## Current status

- **Backend:** Cloudflare Worker deployed at **https://antidoomscroller-api.dinesh21a.workers.dev** (`antidoomscroller-api`).
- **Firebase project:** `antidoomscroller-2026` on Spark — Email/Password + Google Sign-In enabled, Firestore `(default)` in `asia-south1`, Firestore rules/indexes deployed.
- **Worker backend tests:** **110/110** checks pass both in-process and over HTTPS against the deployed Worker, using real Firebase Auth tokens, Firestore, and the Firebase service account. They include live Firestore security-rules checks, invite brute-force throttling, browser-origin/body-size rejection, cap-epoch behavior, and security headers. Test accounts and documents are deleted afterwards.
- **Workers runtime:** verified with `wrangler dev` (local `workerd`) against live Firebase, plus a live Android-app test: signed in, created a household through the Worker, received an invite code, then cleaned up.
- **Android app:** version `0.3.2` calls the Worker for backend operations and includes the security hardening below (R8 shrinking, app-wide FLAG_SECURE, overlay-tap protection, system-CA-only TLS, no backups, sign-out guard, 8-char passwords, picture-in-picture enforcement). Google Sign-In uses AndroidX Credential Manager; email/password and Google sign-in both work. Demo mode and the overlay/Device Owner enforcement engines are unchanged.
- **Release:** `v0.3.2` is built and published by GitHub Actions as `AntiDoomscroller-release.apk` (signed with the release keystore whose SHA-1/SHA-256 are registered in Firebase). `v0.3.2` closes the picture-in-picture bypass and counts PiP time against the limit. `v0.3.1` restored the Google button hidden by R8 resource shrinking in `v0.3.0` with `res/raw/keep.xml`. `v0.2.0` was the first Worker-backed release; `v0.1.0` used Firebase Cloud Functions and is obsolete.
- **Secrets:** none are tracked in git. `google-services.json`, keystores, `.dev.vars`, and service-account JSON are gitignored; CI reads its copies from encrypted GitHub Actions secrets.

> Earlier history contained `app/google-services.json` and a development keystore; both were purged from the rewritten `main` history on 2026-12-25. The Firebase client API key was briefly exposed there: restrict/rotate it in Google Cloud Console if you want to treat it as compromised (API restrictions: Identity Toolkit, Firestore, FCM; Android app restriction: `com.antidoomscroller` + signing SHA-1).

---

## Security hardening (v0.3.0)

### Backend / Worker

- **Every request is authenticated and role-checked server-side** (Firebase ID token verified against Google's RS256 JWKS with `aud`/`iss`/`exp`/`iat`, then household membership and expected role checked inside Firestore transactions).
- **Invite codes are now 8 characters** from a 32-symbol alphabet (40 bits, up from 30 bits). Failed joins are throttled per Firebase account: **10 failures / 15 minutes**, then HTTP 429. Legacy 6-char invites still work until they expire.
- **Cap-epoch binding fixes stale top-ups:** `setLimit` and `removeLimit` advance a per-app epoch (`households/{hid}/limitMeta/{pkg}`; the limit carries `capEpoch`). Grants/codes store the epoch active when issued. Changing or removing a cap makes older top-ups stop counting immediately in the client and makes outstanding codes fail with "limit changed" (the request returns to PENDING for a fresh code). Re-adding an app continues the epoch counter, so old top-ups never revive.
- **Existing one-time-code protections remain:** HMAC-SHA256 with server-only 32-byte pepper, 5-minute TTL, single use, 5 attempts per code, 12 failed attempts / 15 minutes per account, regenerated codes overwrite the stored hash, secrets deleted on use/denial/cancel/exhaustion.
- **Abuse/cost controls:** best-effort 120 requests/minute per authenticated uid per Worker isolate; 64 KiB request-body cap (413); browser `Origin` requests rejected (403); no CORS headers; JSON responses carry `Cache-Control: no-store`, `nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, HSTS.
- **Least privilege:** service-account OAuth token requests only `datastore` + `firebase.messaging` scopes; service account JSON exists only as an encrypted Worker secret and local gitignored `.dev.vars`.
- **No code/token leakage in logs or pushes:** push payloads are data-only and never include codes; logs avoid request bodies and secrets; `/health` exposes only service name/project id/time.
- **Firestore rules verified live** as part of the 110 checks: members can read their household data; outsiders/unauthenticated users get 403; private codes, tokens, hidden pointers, server config, and all client writes are denied.

### Android

- **App-wide `FLAG_SECURE`:** screenshots, screen recording and recent-apps thumbnails of household/code/usage screens are blocked.
- **Overlay/tapjacking protection:** `filterTouchesWhenObscured=true`, plus `setHideOverlayWindows(true)` on Android 12+ (with the manifest `HIDE_OVERLAY_WINDOWS` permission). If an OEM denies the permission, FLAG_SECURE + touch filtering still apply.
- **TLS:** `usesCleartextTraffic=false`; `network_security_config.xml` trusts **system CAs only** (user-added proxy CAs cannot intercept Firebase or Worker traffic) and forbids cleartext. The Worker HTTP client follows **no redirects**, disables caches, and calls only the fixed `https://antidoomscroller-api.dinesh21a.workers.dev` host.
- **Backups/transfer disabled:** `allowBackup=false`, `fullBackupContent=false`, and `data_extraction_rules.xml` excludes all domains from cloud backup and device-to-device transfer.
- **Sign-out guard:** a live-household focus user cannot sign out while any active limit exists ("Ask your partner to remove active limits before signing out"). This closes an in-app one-tap enforcement bypass (clearing app data/uninstalling remains a detectable bypass covered by partner health alerts).
- **Password minimum 8 characters** in the sign-up form (Firebase's server-side default remains the hard floor; configure a stricter Firebase Auth password policy in the console for server-enforced length/complexity).
- **Picture-in-picture cannot bypass limits:** the AccessibilityService also listens for `TYPE_WINDOWS_CHANGED` and `TYPE_WINDOW_STATE_CHANGED` and polls `AccessibilityWindowInfo.isInPictureInPictureMode()`. PiP time is charged to the limited app even while another app is foreground, and once the cap is reached the service invokes `ACTION_DISMISS` on the PiP window root (with `ACTION_EXPAND` as fallback so the normal block overlay takes over). Window-content capability is used only to read the PiP root package name and perform that action - the service does not traverse nodes, read text, or collect keystrokes.
- **Notifications** are marked `VISIBILITY_PRIVATE` so content is hidden on secure lock screens.
- **Release hardening:** R8 code shrinking/obfuscation + resource shrinking enabled; release APK shrank from ~14.5 MB to ~3.3 MB. Verified live on API 37 after R8 + hardening (sign-in → Create household via Worker → invite screen). `app/src/main/res/raw/keep.xml` explicitly keeps the Google Services-generated `default_web_client_id` string, which is looked up dynamically so builds without `google-services.json` still compile; without this keep rule resource shrinking removes it and hides **Continue with Google** (the v0.3.0 regression fixed in v0.3.1).
- **No secrets in git:** config, keystores, `.dev.vars`, `.firebaserc`, and `opencode.json` are untracked/gitignored; history was rewritten to purge earlier accidental config/key commits.

### Top-up bug fix

Changing a cap previously left older grants in `effectiveLimit = base + all today's grants`, so a new/edited cap still included old top-ups. Grants are now filtered by **(app, day, current capEpoch)**. Outstanding codes are bound to the epoch they were issued under and are rejected after a cap change; saving a cap again, or removing and re-adding the app, starts a new epoch. Covered by:
- Android `PolicyEngineTest.changingTheCapInvalidatesOlderTopUps` (10/10 unit tests pass),
- Worker live tests for epoch start (1), cap-change (2), stale-code rejection, new-epoch grants for code and remote paths, and no epoch reuse after remove/re-add.

---

## Architecture

```
┌──────────────────────────── Android app (Kotlin + Compose) ────────────────────────────┐
│  Firebase Auth SDK          Firestore SDK (live reads)        FCM SDK                  │
│  Email/Password, Google     household, limits, requests,      push notifications       │
│  Sign-In (Credential Mgr)   grants, usage, health             (data-only payloads)     │
│                                                                                        │
│  BackendClient (HTTPS + Firebase ID token) ──────────────┐                             │
│  Local room-limited enforcement:                         │                             │
│   AccessibilityService + overlay  /  Device Owner        │                             │
│   Policy engine, TrustedClock, LocalStore, FCM service   │                             │
└──────────────────────────────────────────────────────────┼─────────────────────────────┘
                                                           │ POST /v1/<operation>
                                                           ▼
                                     Cloudflare Worker (free plan, no card)
                                     https://antidoomscroller-api.dinesh21a.workers.dev
                                     - verifies Firebase ID token (Google JWKS, RS256)
                                     - role checks, transactions, code HMAC/attempts, grants
                                     - signs service-account JWT (WebCrypto) for OAuth
                                     - Firestore REST + FCM HTTP v1 with service account
                                                           │
                                                           ▼
                          Firebase Spark (free): Auth, Firestore (asia-south1), FCM
```

- **Firebase Spark limits at two-person scale:** the free daily Firestore/Auth/FCM quotas are far above what two users consume. No billing account is attached to the project.
- **Cloudflare Workers free plan:** about 100,000 requests/day and 10 ms CPU/request; all crypto/REST work fits comfortably. Check Cloudflare's current limits before large-scale use.
- **No Cloud Functions, no Blaze** — `firebase.json` contains only Firestore rules/indexes and Auth provider config.

---

## What is in this repo

| Path | Purpose |
| --- | --- |
| `app/` | Android app (minSdk 26, compile/target SDK 37, Kotlin, Jetpack Compose) |
| `app/src/main/java/com/antidoomscroller/backend/BackendClient.kt` | HTTPS client for the Cloudflare Worker (Firebase ID token auth, JSON codec) |
| `app/src/main/java/com/antidoomscroller/data/` | Repository (Firebase Auth/Firestore/FCM + Worker calls + demo), `LocalStore` |
| `app/src/main/java/com/antidoomscroller/enforcement/` | Policy engine, trusted clock, accessibility service + overlay, Device Owner, usage reconciliation |
| `app/src/main/java/com/antidoomscroller/ui/` | Compose screens for auth, household setup, focus user, partner, unlock dialogs |
| `worker/` | Cloudflare Worker backend (TypeScript, zero runtime dependencies) |
| `worker/src/firebase.ts` | WebCrypto ID-token verification, service-account OAuth, Firestore REST client/transactions, code HMAC helpers |
| `worker/src/app.ts` | All 17 backend operations, validation, role checks, push sending, HTTP router |
| `worker/test/e2e.mjs` | 78-check live backend suite (in-process or against deployed URL); creates/deletes its own test data |
| `worker/wrangler.toml` | Worker name, compatibility date, `FIREBASE_PROJECT_ID` var |
| `firestore.rules` | Members-only reads, all writes server-only, secret collections denied |
| `firebase.json` | Firestore rules/indexes + Auth provider config (no Functions) |
| `.github/workflows/release.yml` | Tests + signed release APK build, artifact upload, GitHub Release on `v*` tags |
| `docs/screenshots/` | Emulator screenshots |
| `keystore/` (gitignored) | Local development/release keystores — never committed |

---

## Features

- **Two roles:** focus user and accountability partner; invite-code pairing; single-use 24 h codes.
- **Limits:** per-app daily cap (1 min–24 h); focus proposes apps, partner activates/edits/removes caps; focus cannot change active limits.
- **Enforcement engines:**
  - **Overlay (standard):** AccessibilityService watches foreground window changes and PiP window state; at the cap a full-screen `TYPE_ACCESSIBILITY_OVERLAY` block screen covers the app, and PiP windows of limited apps are dismissed as soon as the cap is reached. Usage-access permission supplies foreground-time reconciliation. Window-content capability is used only for the PiP window root package name and dismiss/expand action; text and node contents are never read.
  - **Managed Device Owner:** when provisioned, Android's `setPackagesSuspended` suspends limited apps at the cap, including apps not open, and un-suspends on grant or daily reset. The partner sees the engine in protection health.
- **Usage:** foreground counting while screen is on and unlocked, plus time while a limited app is visible in a PiP window (even if another app is in the foreground); daily bucket in household timezone; local usage persisted for offline enforcement; partner sees synced summaries.
- **Unlock choices:** **+5, +15, +30, +60 minutes or rest of day**. Top-ups count only against the **cap epoch** they were issued under: editing or removing a cap clears old top-ups from the effective allowance and invalidates outstanding codes, so re-adding or changing a limit never carries stale top-ups forward.
- **Unlock methods:**
  - **One-time code:** 6 random digits, valid 5 min, single use, max 5 attempts, per-user failure rate limit. Stored only as HMAC-SHA256(pepper, household:request:code) in server-only Firestore; plaintext exists only in the partner's code dialog (with `FLAG_SECURE`). Generating a new code invalidates the old one.
  - **Remote unlock:** partner adds time directly, with or without an open request, from Requests or Limits. No code is typed; the grant syncs to the focus phone through Firestore.
- **Push notifications:** FCM data-only messages (never contain codes) sent by the Worker via HTTP v1: unlock request → partner; code ready / remote unlock / denial → focus; code redeemed / cancelled → partner.
- **Protection health:** focus heartbeat reports permissions, check-in time, engine; partner sees missing permissions / stale check-in / battery warnings.
- **Sign-in:** Email/Password and Google Sign-In (AndroidX Credential Manager + Google ID token exchanged with Firebase Auth).
- **Demo mode:** complete flow on one phone with no account/backend; always uses overlay engine and never suspends packages.

---

## Security model

- Every `/v1/*` request requires `Authorization: Bearer <Firebase ID token>`. The Worker verifies RS256 signatures against Google's secure-token JWKS, plus `aud`/`iss`/`exp`/`iat`.
- Roles are checked server-side from the household document for every operation in a Firestore transaction. Clients cannot write policy, grants, usage, health, secrets, or tokens directly (Firestore rules deny all client writes; all reads are member-scoped).
- Unlock codes: 6 digits generated by the Worker with `crypto.getRandomValues`; HMAC-SHA256 with a random 32-byte pepper stored in `_server/config` (denied to all clients); constant-time compare; expiry, attempts, and failure-rate counters enforced inside transactions; deleted/overwritten on use/regenerate/close.
- The Worker authenticates to Firestore/FCM using a Firebase service-account key stored only as a Cloudflare encrypted secret (`FIREBASE_SERVICE_ACCOUNT_BASE64`). Local dev/test uses a gitignored `worker/.dev.vars`.
- No API keys, service-account JSON, keystore, or passwords are in the repository or rewritten history. `app/google-services.json` contains the client Firebase API key and is gitignored; CI obtains it from the `GOOGLE_SERVICES_JSON` secret.
- **Not a security boundary on normal installs:** a determined phone owner can disable Accessibility, force-stop, clear data, uninstall, use safe mode, or modify the client. The partner sees missing check-ins/permission gaps; Device Owner mode is the stronger path.
- The app is for consensual accountability; it is not covert monitoring software. It reads no screen content or keystrokes.

---

## Cloudflare Worker backend

**URL:** https://antidoomscroller-api.dinesh21a.workers.dev  
**Health:** `GET /health` → `{ "ok": true, "service": "antidoomscroller-api", "projectId": "antidoomscroller-2026", ... }`

### API

`POST /v1/<operation>` with headers `Content-Type: application/json`, `Authorization: Bearer <firebase-id-token>`, and body `{"data": {...}}`.
Success → `{"result": {...}}`; failure → HTTP 4xx/5xx + `{"error": {"status": "...", "message": "..."}}`.

| Operation | Caller | Purpose |
| --- | --- | --- |
| `createHousehold`, `joinHousehold`, `rotateInvite` | signed-in users | Create household as focus/partner, consume single-use invite, rotate invite before both join |
| `proposeApp`, `removeProposedApp` | focus | Propose apps (inert until partner activates); remove only inactive proposals |
| `setLimit`, `removeLimit` | partner | Activate/edit/remove daily caps (1–1440 min) and advance the app's `capEpoch` (invalidates earlier top-ups and outstanding codes) |
| `requestUnlock` | focus | Ask for extra time on an active-limit app; one open request per app (hidden pointer); 2 h request lifetime |
| `issueCode` | partner | Generate/replace 6-digit code bound to the app's current `capEpoch`; requires an active cap; pushes "code ready" (no code) to focus |
| `remoteGrant` | partner | Add time directly for a request or proactively for an active cap; requires active cap, records current `capEpoch` |
| `redeemCode` | focus | Verify code inside a transaction; rejects if the cap was changed/removed (stale epoch); creates grant or decrements attempts |
| `denyRequest`, `cancelRequest` | partner / focus | Close request; destroy any code |
| `heartbeat` | focus | Store protection health + FCM token (private) |
| `registerDevice` | either role | Store FCM token in server-only `privateTokens/{deviceId}` |
| `syncUsage` | focus | Publish sanitized usage summary for recent household-timezone days |
| `syncClock` | any signed-in | Return server time for clock anchoring |

### Worker files and secrets

- `worker/wrangler.toml`: Worker `antidoomscroller-api`, `workers_dev = true`, `preview_urls = false`, var `FIREBASE_PROJECT_ID = "antidoomscroller-2026"`.
- Secret `FIREBASE_SERVICE_ACCOUNT_BASE64`: base64 of the Firebase service-account JSON (`firebase-adminsdk-fbsvc@antidoomscroller-2026.iam.gserviceaccount.com`). Set with:

```powershell
cd worker
npm install
npx wrangler login
# Create a new key in Google Cloud IAM if you need to rotate it, then:
[Convert]::ToBase64String([IO.File]::ReadAllBytes('path\to\service-account.json')) | Set-Clipboard
npx wrangler secret put FIREBASE_SERVICE_ACCOUNT_BASE64   # paste the base64
npm run deploy
```

- For local work, create `worker/.dev.vars` (gitignored; dotenv format) with:
  - `FIREBASE_SERVICE_ACCOUNT_BASE64=<base64>`
  - `FIREBASE_PROJECT_ID=antidoomscroller-2026`
- **Rotating the service-account key:** create a new JSON key for the service account, update the Worker secret (and local `.dev.vars`), verify `/health` + `npm run test:e2e`, then delete the old key in Google Cloud IAM.
- The Worker uses only built-in WebCrypto/fetch; `npm install` is needed only for dev tooling (`wrangler`, `typescript`, `tsx`). Worker bundle size is about 61 KiB / 14 KiB gzip.

### Tests

```powershell
cd worker
npm run typecheck
npm run test:e2e                       # in-process handler, real Firebase
$env:WORKER_URL='https://antidoomscroller-api.dinesh21a.workers.dev'
npm run test:e2e                       # full suite over HTTPS against deployed Worker
```

The live suite requires the local gitignored `worker/.dev.vars` and `app/google-services.json`; it creates three temporary Auth users and one household, runs the checks, then deletes all test accounts and documents. Last run: **110/110 checks passed** both in-process and against the deployed Worker (including live Firestore-rules checks, invite-attempt throttling, origin/body-size rejection, security headers, and cap-epoch invalidation).

Local runtime check: `npm run dev` (Wrangler/workerd) + create-household smoke test passed against live Firebase and was cleaned up.

---

## Android app

- Backend calls go through `BackendClient.call()` → Worker with a fresh Firebase ID token; on HTTP 401 it force-refreshes the token once. Errors from the Worker are shown using the Worker's message.
- Firebase Auth, Firestore listeners, and FCM continue to use the Firebase SDK directly on the Spark plan.
- **Google Sign-In:** `AuthScreen` shows **Continue with Google**; `GetGoogleIdOption` with server client ID from generated `default_web_client_id`; returns a Google ID token to Firebase Auth. `googleid` is pinned to `1.1.1` because 1.2.x requires Kotlin 2.4 metadata while this project uses Kotlin 2.2.
- **Release/CI:** `.github/workflows/release.yml` uses five repository secrets: `GOOGLE_SERVICES_JSON`, `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`. Missing secrets fail the job early. Production-signed APKs are uploaded as artifact `AntiDoomscroller-release-apk` (file `AntiDoomscroller-release.apk`); `v*` tags also publish a GitHub Release.
- Local release signing uses the gitignored release keystore at `keystore/release.jks` with its passwords in `keystore/keystore.properties`; SHA-1 `50:00:86:54:4D:E6:44:B7:51:BA:E8:79:AA:1F:A0:7A:7E:CB:B2:6F` and SHA-256 `44:B2:B4:F4:EB:F1:5B:09:FC:46:05:5D:62:DB:E0:00:99:A8:FC:08:03:D7:62:B0:D0:8B:87:F1:22:32:02:99` are registered in Firebase. Back this keystore up securely; future releases need it (or update the GitHub signing secrets and register the new SHA).
- Local debug/release builds with the ignored `app/google-services.json` and keystore: `.\gradlew.bat :app:testDebugUnitTest :app:assembleRelease` (set `JAVA_HOME` to Android Studio's JBR). Unit tests: 10/10 pass.
- The APK does **not** need the service-account secret; only the Worker holds it.

### Enforcement details

- Daily bucket uses household timezone; `TrustedClock` anchors to server time via Worker `serverTime` responses, then uses `elapsedRealtime`; moving the device clock backwards cannot reset the local day bucket.
- Overlay: `TYPE_ACCESSIBILITY_OVERLAY` block screen hosted by the AccessibilityService; removed on screen-off without forgetting the underlying app; IME/System UI events ignored while blocked; foreground recovery via UsageStats events after service re-binds. PiP windows are detected across windows/events (with polling each enforcement tick), charged as usage, and closed with `ACTION_DISMISS` at the cap; `ACTION_EXPAND` is the fallback.
- Device Owner: suspend/un-suspend limited packages with `DevicePolicyManager.setPackagesSuspended`; disable via Protection → Disable managed mode. Provision with `adb shell dpm set-device-owner com.antidoomscroller/com.antidoomscroller.admin.FocusDeviceAdminReceiver` on a fresh/reset test phone (not runtime-tested on physical hardware here).

---

## Firebase project

| Setting | Value / status |
| --- | --- |
| Project ID / number | `antidoomscroller-2026` / `301979735654` |
| Plan | **Spark (free)** — no billing account, no Cloud Functions |
| Android app | `com.antidoomscroller` → `1:301979735654:android:fd5d83faeb99de35913fa7` |
| Auth | Email/Password + Google enabled; live REST sign-up/delete probe succeeded |
| Firestore | `(default)` in `asia-south1`; rules and indexes deployed (`firebase deploy --only firestore`) |
| Registered SHA-1/SHA-256 | Local development keystore (ignored) and release keystore (ignored) — fingerprints registered in Firebase |
| Client config | `app/google-services.json` local + gitignored; CI uses `GOOGLE_SERVICES_JSON` secret |
| Service account | `firebase-adminsdk-fbsvc@antidoomscroller-2026.iam.gserviceaccount.com`; key only in Cloudflare secret + local `.dev.vars` |

- **Google OAuth consent screen:** if a real phone shows *"Access blocked"* / app-in-testing, open Google Cloud Console → APIs & Services → OAuth consent screen for `antidoomscroller-2026`, set publishing status to **In production** (scopes: email/profile/openid), or add test Gmail addresses. Real Google-account sign-in on a physical phone has not been verified here; the accountless emulator correctly showed the friendly "No Google account" message after reaching Google Play services.
- **Firestore layout** (unchanged, clients read-only for members, all writes via Worker):
  - `households/{hid}` + `limits/{pkg}`, `unlockRequests/{id}`, `grants/{id}`, `usage/{day}`, `devices/{id}`
  - server-only: `privateCodes/{requestId}`, `privateTokens/{deviceId}`, `openRequests/{pkg}`, `inviteCodes/{code}`, `_userHouseholds/{uid}`, `_rateLimits/{uid}`, `_server/config`
- No composite indexes required (all Worker and client reads are point reads or single-field collection queries).

---

## Releases and GitHub Actions

- **Latest release:** [v0.3.2](https://github.com/kingslayer008/AntiDoomscroller/releases/tag/v0.3.2) - security-hardened APK with the cap-epoch top-up fix, R8 shrinking, restored Google Sign-In button, and the picture-in-picture bypass fix, built by GitHub Actions (tag workflow run `51763706305` passed; main run `51763700935` passed).
  - Asset `AntiDoomscroller-release.apk`, versionCode `5`, versionName `0.3.2`, signed with the release key (`CN=AntiDoomscroller`, SHA-1 `50:00:86:54:4D:E6:44:B7:51:BA:E8:79:AA:1F:A0:7A:7E:CB:B2:6F`).
  - SHA-256: `5e036d5f478865723e84a61a1cd95ef9fde6835e2baab26a869bef91a7603366` (downloaded from the release and re-hashed to verify; installed published APK shows **Continue with Google** and its AccessibilityService subscribes to `TYPE_WINDOWS_CHANGED`).
- **Earlier releases:** v0.3.1 (versionCode `4`) fixed Google Sign-In but did not block picture-in-picture; v0.3.0 (versionCode `3`) hid Google Sign-In; v0.2.0 was the first Worker-backed build (no security hardening); v0.1.0 used Firebase Cloud Functions and requires Blaze. Use v0.3.2.
- Workflow: `.github/workflows/release.yml` — on push/PR/manual run: installs Temurin JDK 21 + Android SDK 37, validates the five secrets, writes `app/google-services.json`, decodes the release keystore, runs `:app:testDebugUnitTest :app:assembleRelease`, uploads artifact **`AntiDoomscroller-release-apk`** and, for `v*` tags, publishes a GitHub Release.
- **Cloudflare Worker deployment is manual** (`cd worker && npm run deploy`). If you later want CI deployment, add `CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID` as GitHub secrets and a small workflow using `cloudflare/wrangler-action`.

---

## Quick start for users

1. Download the latest APK from the [v0.3.2 release](https://github.com/kingslayer008/AntiDoomScroller/releases/tag/v0.3.2) (asset `AntiDoomscroller-release.apk`) and install it (Android 8.0+; allow install from that source).
2. Sign in with Google or email; create a household as Focus user (or join with a partner's code).
3. Partner joins with the invite code, then sets caps under **Limits**; focus user enables Usage access + Accessibility on **Protection**.
4. At the daily cap the app blocks. Requests can be answered by remote unlock or a one-time code.
5. Demo mode is still available from the sign-in screen (local only, no backend).

Release checksum: see `AntiDoomscroller-release.apk.sha256` on the release.

---

## Verified / test checklist

- [x] Worker logic: **110/110** live checks pass in-process and against `https://antidoomscroller-api.dinesh21a.workers.dev` (roles, 8-char invites, invite brute-force throttle, limits, request dedupe, cap-epoch top-up invalidation + stale-code rejection, code secrecy/regeneration/replay/attempt exhaustion, remote and proactive grants, deny/cancel, usage sanitization, heartbeat, token privacy, live Firestore-rules denials, origin/body-size rejection, security headers).
- [x] Worker runtime: Wrangler/workerd local dev handled real Auth token verification + create-household against live Firebase.
- [x] Android end-to-end: release APK with R8 + all hardening signed in with a real test account through the app UI, created a household through the deployed Worker, and displayed the invite/waiting screen; test data cleaned up. (App-wide FLAG_SECURE intentionally blocks screenshots of the hardened UI.)
- [x] Android: 10/10 unit tests (including cap-epoch top-up reset); debug and release builds succeed; R8 release installs/runs live; GitHub Actions release workflow validated.
- [x] Secret hygiene: tracked files and reachable history contain no Firebase config, API key, keystore, or service-account data; config/keystores live only in ignored local files and GitHub/Cloudflare secrets.
- [x] Demo flow on API 37 emulator: limit editing, 1-minute cap, foreground counting, block overlay, code request/redemption, remote unlock, service re-bind recovery.
- [x] Picture-in-picture enforcement on API 37 emulator: with a 1-minute cap and PiP active over the launcher, usage accrued in real time; at 60 s the service dismissed the PiP window with `ACTION_DISMISS`. The test harness was debug-only and is not shipped.
- [x] Google Sign-In UI: button shown; accountless emulator reaches Google Play services and displays the friendly no-account message in debug and release builds.
- [ ] Real Google-account sign-in on a physical phone (OAuth consent screen may need publishing/test users).
- [ ] Real FCM delivery to physical devices (tokens are stored and the Worker sends via HTTP v1; only fake-token registration was exercised in automated tests).
- [ ] Two-phone full live run without demo (sign-in → join → propose → cap → block → unlock) — Worker API and Android create-household path are verified; full UI pairing across two physical phones is still worth a manual pass.
- [ ] Device Owner provisioning/test on a physical phone.
- [ ] OEM background-kill matrix (Pixel/Samsung/Xiaomi/Oppo/Vivo).

---

## Known limitations

1. **Normal-install enforcement is bypassable** by a determined phone owner (disable Accessibility, force-stop, clear data, uninstall, safe mode, modified client). Protection health alerts the partner. Device Owner is the stronger mode but requires provisioning.
2. **Unlocking requires connectivity** for both code issuance/redemption and remote grants; limits keep enforcing offline with cached policy/grants.
3. **One focus device per household** is assumed by the data model (usage/grants keyed by household/day).
4. **Cloudflare free plan limits** (~100k requests/day, 10 ms CPU/request as of this writing) are ample for two people but not for large-scale multi-tenant use. Cold starts add some latency.
5. **Service-account key custody:** the Worker secret can read/write the whole Firebase project. Restrict Cloudflare account access and rotate the key if leaked. The old service-account key generation used the signed-in Firebase CLI session; delete unused keys in IAM when rotating.
6. **Google Play policy:** using AccessibilityService to block other apps is not a good fit for a standard Play release; direct APK or Device Owner/enterprise distribution fits better. OAuth consent screen publishing may also be required for real Google accounts.
7. **No account deletion / leave-household UI** yet; clear app data and delete docs/users in the console (or via Admin REST) for now.
8. **Not for covert monitoring**; both parties should consent and know what is shared.

---

## Troubleshooting

| Symptom | Fix |
| --- | --- |
| `NOT_FOUND` on Create household | You are on the old **v0.1.0** APK, which calls Firebase Cloud Functions (never deployed). Install the latest v0.3.2 APK, which calls the Worker. |
| YouTube PiP still plays after the cap | Update to **v0.3.2+**. PiP time now counts against the limit and the floating window is dismissed at the cap. If it persists, make sure Accessibility is enabled on the Protection tab and reopen the app. |
| "Can't reach the unlock service" / network error | Check `https://antidoomscroller-api.dinesh21a.workers.dev/health`; ensure the phone has internet. Worker errors: `cd worker && npx wrangler tail`. |
| Worker returns 500 on first call | Secret missing/invalid. `npx wrangler secret list`; re-set `FIREBASE_SERVICE_ACCOUNT_BASE64` with `npx wrangler secret put`. Service account needs Firestore + FCM permissions (Firebase Admin SDK service agent). |
| 401 / "Sign in again" | Firebase ID token expired/revoked; sign out and in. The client already force-refreshes once on 401. |
| Google button says no Google account | Expected on a device/emulator with no Google account. Add one in Android Settings or use email. |
| Google says "Access blocked" / app in testing | Publish the OAuth consent screen in Google Cloud Console or add test Gmail addresses under Test users. |
| Google fails with DEVELOPER_ERROR / ApiException 10 | The signing certificate SHA-1 is not registered on the Firebase Android app. Register it and rebuild/re-download config if the web client changed. |
| Invite code invalid | Codes are single-use, expire after 24 h, and rotate when regenerated. Use the latest code. |
| Usage stays 0 / app doesn't lock | Protection tab must show Usage access and Accessibility enabled; disable battery optimization; reopen the app after granting permissions. Partner health reports missing permissions/stale check-ins. |
| No background notification | Allow notifications (Android 13+); Google Play services required for Google Sign-In and FCM; open the app once to register the FCM token. Real-device FCM delivery is on the verification checklist. |
| Build fails on `google-services.json` / keystore | Both are gitignored. Place local copies at `app/google-services.json` and `keystore/keystore.properties` + keystore file, or add the five GitHub Actions secrets for CI. |

---

## Screenshots (API 37 emulator)

| Welcome | Block screen | Partner request |
| --- | --- | --- |
| ![Welcome](docs/screenshots/01-welcome.png) | ![Block screen](docs/screenshots/02-block-screen.png) | ![Partner request](docs/screenshots/03-partner-request.png) |

| Unlock choices | Focus code entry | After code redemption | Live sign-in (Google + email) |
| --- | --- | --- | --- |
| ![Unlock choices](docs/screenshots/04-unlock-options.png) | ![Code entry](docs/screenshots/05-focus-code-entry.png) | ![After unlock](docs/screenshots/06-after-unlock.png) | ![Live sign-in](docs/screenshots/07-live-auth.png) |

![Live household created through the Cloudflare Worker](docs/screenshots/09-live-worker-household.png)

*The invite code shown was a test household; it was deleted after verification.*
