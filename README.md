# AntiDoomscroller

An Android app for daily app limits with a human key holder. The **focus user** picks the apps that distract them; an **accountability partner** sets the daily cap and is the only one who can add more time — by reading out a one-time code shown only on the partner's phone, or by unlocking the app remotely.

**No Firebase Blaze plan and no billing account are required.** Firebase stays on the free **Spark** plan for Authentication, Firestore and Cloud Messaging, while the server-authoritative backend runs on a **Cloudflare Worker** (free plan, no credit card). Cloud Functions are no longer used.

---

## Current status

- **Backend:** Cloudflare Worker deployed at **https://antidoomscroller-api.dinesh21a.workers.dev** (`antidoomscroller-api`).
- **Firebase project:** `antidoomscroller-2026` on Spark — Email/Password + Google Sign-In enabled, Firestore `(default)` in `asia-south1`, Firestore rules/indexes deployed.
- **Worker backend tests:** **78/78** checks pass both in-process and over HTTPS against the deployed Worker, using real Firebase Auth tokens, Firestore, and the Firebase service account. Test accounts and documents are deleted afterwards.
- **Workers runtime:** verified with `wrangler dev` (local `workerd`) against live Firebase, plus a live Android-app test: signed in, created a household through the Worker, received an invite code, then cleaned up.
- **Android app:** version `0.2.0` now calls the Worker for backend operations. Google Sign-In uses AndroidX Credential Manager; email/password and Google sign-in both work. Demo mode and the overlay/Device Owner enforcement engines are unchanged.
- **Release:** `v0.2.0` is built and published by GitHub Actions as `AntiDoomscroller-release.apk` (signed with the release keystore whose SHA-1/SHA-256 are registered in Firebase). `v0.1.0` is the earlier, now-obsolete build that used Firebase Cloud Functions and required Blaze.
- **Secrets:** none are tracked in git. `google-services.json`, keystores, `.dev.vars`, and service-account JSON are gitignored; CI reads its copies from encrypted GitHub Actions secrets.

> Earlier history contained `app/google-services.json` and a development keystore; both were purged from the rewritten `main` history on 2026-12-25. The Firebase client API key was briefly exposed there: restrict/rotate it in Google Cloud Console if you want to treat it as compromised (API restrictions: Identity Toolkit, Firestore, FCM; Android app restriction: `com.antidoomscroller` + signing SHA-1).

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
  - **Overlay (standard):** AccessibilityService watches foreground window changes; at the cap a full-screen `TYPE_ACCESSIBILITY_OVERLAY` block screen covers the app. Usage-access permission supplies foreground-time reconciliation. The service does not read screen content.
  - **Managed Device Owner:** when provisioned, Android's `setPackagesSuspended` suspends limited apps at the cap, including apps not open, and un-suspends on grant or daily reset. The partner sees the engine in protection health.
- **Usage:** foreground-only counting while screen is on and unlocked; daily bucket in household timezone; local usage persisted for offline enforcement; partner sees synced summaries.
- **Unlock choices:** **+5, +15, +30, +60 minutes or rest of day**.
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
| `setLimit`, `removeLimit` | partner | Activate/edit/remove daily caps (1–1440 min) |
| `requestUnlock` | focus | Ask for extra time on an active-limit app; one open request per app (hidden pointer); 2 h request lifetime |
| `issueCode` | partner | Generate/replace 6-digit code for an open request; pushes "code ready" (no code) to focus |
| `remoteGrant` | partner | Add time directly for a request or proactively for an active cap |
| `redeemCode` | focus | Verify code inside a transaction; creates grant or decrements attempts |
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

The live suite requires the local gitignored `worker/.dev.vars` and `app/google-services.json`; it creates three temporary Auth users and one household, runs the checks, then deletes all test accounts and documents. Last run: **78/78 checks passed** against the deployed Worker.

Local runtime check: `npm run dev` (Wrangler/workerd) + create-household smoke test passed against live Firebase and was cleaned up.

---

## Android app

- Backend calls go through `BackendClient.call()` → Worker with a fresh Firebase ID token; on HTTP 401 it force-refreshes the token once. Errors from the Worker are shown using the Worker's message.
- Firebase Auth, Firestore listeners, and FCM continue to use the Firebase SDK directly on the Spark plan.
- **Google Sign-In:** `AuthScreen` shows **Continue with Google**; `GetGoogleIdOption` with server client ID from generated `default_web_client_id`; returns a Google ID token to Firebase Auth. `googleid` is pinned to `1.1.1` because 1.2.x requires Kotlin 2.4 metadata while this project uses Kotlin 2.2.
- **Release/CI:** `.github/workflows/release.yml` uses five repository secrets: `GOOGLE_SERVICES_JSON`, `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`. Missing secrets fail the job early. Production-signed APKs are uploaded as artifact `AntiDoomscroller-release-apk` (file `AntiDoomscroller-release.apk`); `v*` tags also publish a GitHub Release.
- Local release signing uses the gitignored release keystore at `keystore/release.jks` with its passwords in `keystore/keystore.properties`; SHA-1 `50:00:86:54:4D:E6:44:B7:51:BA:E8:79:AA:1F:A0:7A:7E:CB:B2:6F` and SHA-256 `44:B2:B4:F4:EB:F1:5B:09:FC:46:05:5D:62:DB:E0:00:99:A8:FC:08:03:D7:62:B0:D0:8B:87:F1:22:32:02:99` are registered in Firebase. Back this keystore up securely; future releases need it (or update the GitHub signing secrets and register the new SHA).
- Local debug/release builds with the ignored `app/google-services.json` and keystore: `.\gradlew.bat :app:testDebugUnitTest :app:assembleRelease` (set `JAVA_HOME` to Android Studio's JBR). Unit tests: 9/9 pass.
- The APK does **not** need the service-account secret; only the Worker holds it.

### Enforcement details

- Daily bucket uses household timezone; `TrustedClock` anchors to server time via Worker `serverTime` responses, then uses `elapsedRealtime`; moving the device clock backwards cannot reset the local day bucket.
- Overlay: `TYPE_ACCESSIBILITY_OVERLAY` block screen hosted by the AccessibilityService; removed on screen-off without forgetting the underlying app; IME/System UI events ignored while blocked; foreground recovery via UsageStats events after service re-binds.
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

- **Latest release:** [v0.2.0](https://github.com/kingslayer008/AntiDoomScroller/releases/tag/v0.2.0) — APK built by GitHub Actions with the Worker backend (tag workflow run `51735009720` passed; main run `51734988466` passed).
  - Asset `AntiDoomscroller-release.apk`, versionCode `2`, versionName `0.2.0`, signed with the release key (`CN=AntiDoomscroller`, SHA-1 `50:00:86:54:4D:E6:44:B7:51:BA:E8:79:AA:1F:A0:7A:7E:CB:B2:6F`).
  - SHA-256: `b6af1c5e6d7597516ce665fed90efc7b33980a0e6e8e78cb6cdf25a3215b70ed` (downloaded from the release and re-hashed to verify).
- **Earlier release:** v0.1.0 used Firebase Cloud Functions; do not use it without Blaze. It is superseded by v0.2.0.
- Workflow: `.github/workflows/release.yml` — on push/PR/manual run: installs Temurin JDK 21 + Android SDK 37, validates the five secrets, writes `app/google-services.json`, decodes the release keystore, runs `:app:testDebugUnitTest :app:assembleRelease`, uploads artifact **`AntiDoomscroller-release-apk`** and, for `v*` tags, publishes a GitHub Release.
- **Cloudflare Worker deployment is manual** (`cd worker && npm run deploy`). If you later want CI deployment, add `CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID` as GitHub secrets and a small workflow using `cloudflare/wrangler-action`.

---

## Quick start for users

1. Download the latest APK from the [v0.2.0 release](https://github.com/kingslayer008/AntiDoomScroller/releases/tag/v0.2.0) (asset `AntiDoomscroller-release.apk`) and install it (Android 8.0+; allow install from that source).
2. Sign in with Google or email; create a household as Focus user (or join with a partner's code).
3. Partner joins with the invite code, then sets caps under **Limits**; focus user enables Usage access + Accessibility on **Protection**.
4. At the daily cap the app blocks. Requests can be answered by remote unlock or a one-time code.
5. Demo mode is still available from the sign-in screen (local only, no backend).

Release checksum: see `AntiDoomscroller-release.apk.sha256` on the release.

---

## Verified / test checklist

- [x] Worker logic: **78/78** live checks pass in-process and against `https://antidoomscroller-api.dinesh21a.workers.dev` (roles, invites, limits, request dedupe, code secrecy/regeneration/replay/attempt exhaustion, remote and proactive grants, deny/cancel, usage sanitization, heartbeat, token privacy).
- [x] Worker runtime: Wrangler/workerd local dev handled real Auth token verification + create-household against live Firebase.
- [x] Android end-to-end: release APK signed in with a real test account through the app UI, created a household through the deployed Worker, and displayed the invite/waiting screen; test data cleaned up.
- [x] Android: 9/9 unit tests; debug and release builds succeed; Gradle wrapper; GitHub Actions release workflow validated (previous tag runs with the same Android workflow passed).
- [x] Demo flow on API 37 emulator: limit editing, 1-minute cap, foreground counting, block overlay, code request/redemption, remote unlock, service re-bind recovery.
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
| `NOT_FOUND` on Create household | You are on the old **v0.1.0** APK, which calls Firebase Cloud Functions (never deployed). Install the latest v0.2.0 APK, which calls the Worker. |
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
