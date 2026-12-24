# AntiDoomscroller

An Android app for daily app limits with a human key holder. The **focus user** picks the apps that distract them; an **accountability partner** sets the daily cap and is the only one who can add more time ΓÇö either by reading out a one-time code shown only on the partner's phone, or by unlocking the app remotely.

Built with Kotlin + Jetpack Compose on Android, and Firebase Auth + Firestore + Cloud Functions + FCM on the backend.

> **Current status:** the Android app, Cloud Functions and Firestore rules compile/test in this workspace. The direct-install demo APK was exercised on an Android 16/API 37 emulator: demo flow, limit editing, real foreground counting, block overlay, request -> partner code -> redemption -> unlock, and remote unlock. The backend suite (`76` checks: roles, invite consumption, code secrecy/regeneration/attempt limits, remote grants, usage/heartbeat sync, FCM token privacy and Firestore rules) passes against local Firebase emulators.
>
> A dedicated Firebase project has now been created and configured for this app - **`antidoomscroller-2026`** - with the Android app registered, Email/Password **and Google Sign-In** enabled, Firestore created in `asia-south1`, and Firestore rules/indexes deployed. The local (gitignored) `app/google-services.json` and **`dist/AntiDoomscroller-live.apk`** exist only in this working copy. The Google OAuth web client and Android SHA-1/SHA-256 fingerprints are configured in Firebase. **No Firebase config, API key, keystore, or password is tracked in git.**
>
> **GitHub Actions:** `.github/workflows/release.yml` runs tests and builds a production-signed release APK on pushes/PRs/manual dispatch, uploading it as the `AntiDoomscroller-release-apk` artifact and publishing a GitHub Release for `v*` tags. It reads `google-services.json` and the release keystore from **five required GitHub Actions secrets** - add them before the next run. See **[GitHub Actions - release APK](#github-actions--release-apk)**.
>
> **One live step remains:** Cloud Functions require the **Blaze** plan. Until Blaze is enabled and `firebase deploy --only functions` succeeds, live sign-in works but creating/joining a household shows a backend error. See **[Current Firebase project](#current-firebase-project-configured)** for the exact remaining command. A real Google-account sign-in and Device Owner provisioning on physical hardware are also still yours to run.

---

## What is in this repo

| Path | Purpose |
| --- | --- |
| `app/` | Android app (minSdk 26, target/compile SDK 37) |
| `app/src/main/java/com/antidoomscroller/enforcement/` | Policy engine, trusted clock, accessibility service, overlay host, Device Owner enforcement, permission checks |
| `app/src/main/java/com/antidoomscroller/data/` | Firebase + demo repository, durable local store |
| `app/src/main/java/com/antidoomscroller/ui/` | Compose screens for auth, household setup, focus user, partner, unlock UI |
| `functions/` | Firebase Cloud Functions v2 (TypeScript), region `asia-south1` |
| `functions/test/e2e.mjs` | Backend end-to-end suite for local Firebase emulators (76 checks) |
| `firestore.rules` | Read-only-for-members rules; all writes are server-only |
| `firestore.indexes.json` | No composite indexes needed |
| `firebase.json` | Deploy config and emulator ports |
| `dist/` | Direct-install APK output |

---

## Screenshots (API 37 emulator)

| Welcome | Block screen | Partner request |
| --- | --- | --- |
| ![Welcome](docs/screenshots/01-welcome.png) | ![Block screen](docs/screenshots/02-block-screen.png) | ![Partner request](docs/screenshots/03-partner-request.png) |

| All unlock choices | Focus code entry | After code redemption | Live Firebase sign-in |
| --- | --- | --- | --- |
| ![Unlock options](docs/screenshots/04-unlock-options.png) | ![Code entry](docs/screenshots/05-focus-code-entry.png) | ![After unlock](docs/screenshots/06-after-unlock.png) | ![Live auth](docs/screenshots/07-live-auth.png) |

---

## The product in one minute

1. One person creates an account and a household as **Focus user**; the other joins with the invite code as **Accountability partner** (or the partner creates and the focus user joins).
2. The focus user opens **Today ΓåÆ Choose apps to limit** and proposes apps. Each starts as a 60 min/day proposal.
3. The partner opens **Limits**, sets the cap (1 minuteΓÇô24 hours) or removes the app. The focus user cannot raise, remove, or activate a cap.
4. The focus user's phone counts foreground time only while the screen is on and unlocked, for limited apps only. At the cap, the app is blocked.
5. To get more time, the focus user asks from the block screen or app. The partner chooses **5, 15, 30, 60 minutes or rest of day** and can:
   - **Unlock remotely** ΓÇö applies immediately as soon as the focus phone is in sync; no code needs typing.
   - **Generate a 6-digit code** ΓÇö shown only on the partner's phone, expires after 5 minutes, single use, 5 attempts. Read it out; the focus user types it in.
6. A top-up adds to today's allowance. At midnight in the household's timezone the daily usage and all top-ups reset; the base cap returns.
7. The partner sees whether protection is actually working on the focus phone (permissions, last check-in, engine) and gets an alert when something is off.

### Two enforcement engines

The app automatically uses the strongest engine available on the focus device:

| Engine | When active | How it blocks | Bypass resistance |
| --- | --- | --- | --- |
| **Overlay** (standard) | Any normal install | The AccessibilityService watches foreground window changes. At the cap, a full-screen `TYPE_ACCESSIBILITY_OVERLAY` block screen covers the app. Usage access counts foreground time. | Bypassable by disabling Accessibility, force-stop, clearing app data, uninstall, safe mode, or a modified client. The partner sees missing check-ins / off permissions. |
| **Managed Device Owner** | Phone provisioned as Device Owner (`dpm set-device-owner ΓÇª`) | Android's `DevicePolicyManager.setPackagesSuspended` suspends limited apps at the cap ΓÇö even apps not currently open ΓÇö and the daily reset or a partner grant un-suspends them. Uninstall is blocked while limits are active. | Strong for a personal phone. A determined owner with ADB/factory reset can still remove Device Owner. Requires provisioning (fresh device / factory reset) and is not needed for casual use. |

The **overlay** engine needs both **Usage access** and the **Accessibility service**. The Accessibility service is declared with `canRetrieveWindowContent="false"` and only receives `typeWindowStateChanged` events (to know which package is in front). It does not read screen content or keystrokes. The overlay is hosted by the service, so no `SYSTEM_ALERT_WINDOW` permission is required.

In **demo mode** the app always uses the overlay engine and never suspends packages or removes Device Owner, even if the test phone happens to be provisioned.

### What the partner can and cannot see

- **Can see:** limited-app foreground time for today, unlock requests and notes, grants/top-ups, protection health on the focus phone (permissions, last check-in, engine type), names and household timezone.
- **Cannot see:** screen content, keystrokes, notifications, non-limited app usage, or any plaintext unlock code from another device. Codes exist only in the `issueCode` response to the authenticated partner and on the partner's screen (with `FLAG_SECURE` and screenshot protection).

---

## Quick start ΓÇö direct APKs

Two installable APKs are in `dist/`:

| APK | Use it for | Firebase |
| --- | --- | --- |
| `AntiDoomscroller-live.apk` | Real two-person use with project `antidoomscroller-2026` | Configured (Email/Password + Google Sign-In + Firestore live; Cloud Functions deploy pending Blaze) |
| `AntiDoomscroller-demo.apk` | Trying the complete flow on one phone, no account or backend | Demo only |

Install the chosen APK on an Android phone (Android 8.0+), allowing install from that source if prompted.

**Live APK:** use **Continue with Google** or email to sign in. Sign-in and account creation work right now. Creating/joining a household and unlocking require Cloud Functions; until Blaze is enabled and functions are deployed, those calls show an error, so use the demo APK to exercise the full flow in the meantime. After deploying functions, no rebuild is needed.

### Demo APK walkthrough

1. Install `dist/AntiDoomscroller-demo.apk` and open the app ΓåÆ **Explore the demo**.
2. Try the demo as a single phone:
   - As **Focus user (Maya)**: **Choose apps to limit** ΓåÆ pick an app (e.g. Clock/Chrome). It waits for the partner's cap.
   - Tap **SWITCH** on the demo strip ΓåÆ **Limits** ΓåÆ **Set daily limit** on the proposed app. For a quick test choose 1 minute.
   - Switch back to Focus ΓåÆ **Protection** ΓåÆ enable **Usage access** and **Accessibility service** (and optionally notifications/battery).
   - Open the limited app and keep it in the foreground for the cap duration. At the cap the full-screen block overlay appears.
   - Tap **Ask Jordan for more time** ΓåÆ choose 5 minutes ΓåÆ send. Switch to Partner ΓåÆ **Requests** ΓåÆ **Respond with time**. Try both **Unlock remotely now** and **Generate a 6-digit code instead**.
   - For the code route, switch to Focus ΓåÆ **Requests**, enter the 6 digits. Time is added and the overlay disappears / the app becomes usable again.
3. The demo is local to the phone and in-memory for the session; it clears on re-entering demo or signing out. It never talks to Firebase.

> Sideloaded builds: Android 13+ may block enabling Accessibility for apps installed outside a store. Go to **App info ΓåÆ three-dot menu ΓåÆ Allow restricted settings**, then enable AntiDoomscroller under **Accessibility**. The app repeats this hint in Protection ΓåÆ Required permissions.

### Build the APK yourself

Prerequisites: JDK 17+ (Android Studio's JBR works) and Android SDK Platform 37 / Build-Tools 36. Gradle wrapper (Gradle 9.6) is included.

```powershell
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
.\gradlew.bat :app:assembleDebug
# output: app\build\outputs\apk\debug\app-debug.apk
```

`local.properties` points at the local Android SDK. With no `app/google-services.json`, the APK is the local demo build. With that file present, the Google Services Gradle plugin is applied automatically and live Firebase code paths activate.

Unit tests for the daily-limit rules:

```powershell
.\gradlew.bat :app:testDebugUnitTest
```

### Backend emulator tests (no Firebase project needed)

The Cloud Functions, Firestore rules and role boundaries can be verified locally before you create a project. The first run downloads the Firestore emulator (Java is required); functions run in the emulator with the local Node runtime.

```powershell
# terminal 1, repo root
firebase emulators:start --only auth,firestore,functions --project demo-antidoom

# terminal 2
cd functions
npm run test:e2e
```

The suite starts from accounts created through the Auth emulator, then checks: invite codes are single-use and expire; partner-only operations reject the focus user and vice versa; focus cannot set/remove limits; clients cannot write Firestore docs directly; code hashes are server-only and plaintext never appears in the request doc or secret doc; wrong codes count down from 4 attempts left to 0 and reset the request; regeneration invalidates the old code; replay, denied and cancelled requests fail; remote grants work with a request and proactively, destroy unused codes and accept only 5/15/30/60/rest-of-day; usage sync sanitizes keys and rejects old days; heartbeats are focus-only; FCM tokens are private; `syncClock` needs auth. The last run passed **76/76** checks.

---

## Current Firebase project (configured)

Project **`antidoomscroller-2026`** (display name *AntiDoomscroller*) was created in the account signed in to this workspace, and this app is wired to it:

| Setting | Value / status |
| --- | --- |
| Project ID / number | `antidoomscroller-2026` / `301979735654` |
| Android app | `com.antidoomscroller` ΓåÆ app ID `1:301979735654:android:fd5d83faeb99de35913fa7` |
| Config files | `app/google-services.json` is **gitignored/local only** (contains API keys); CI receives it through the `GOOGLE_SERVICES_JSON` secret. `.firebaserc` is local/gitignored. |
| Email/Password auth | **Enabled** - live REST sign-up followed by delete succeeded |
| Google Sign-In | **Enabled** - OAuth web client created; Android SHA-1/SHA-256 fingerprints registered in Firebase (not committed as files) |
| Firestore | Database `(default)` created in **`asia-south1`** |
| Security rules / indexes | **Deployed** (`firebase deploy --only firestore` via Firebase MCP succeeded) |
| Cloud Functions | Code ready and emulator-tested; **not deployed - project is on Spark. Blaze billing is required.** |
| Live APK | `dist/AntiDoomscroller-live.apk` - local release-mode build with Google Sign-In (signed with the local gitignored development keystore) |
| CI build | `.github/workflows/release.yml` -> production-signed release APK using GitHub Actions secrets (not yet configured in the repository); no key material in git |
| Demo APK | `dist/AntiDoomscroller-demo.apk` (local only; no Firebase config) |

**Remaining live step:** open the Firebase console ΓåÆ Usage and billing ΓåÆ upgrade to **Blaze** (link: `https://console.firebase.google.com/project/antidoomscroller-2026/usage/details`), attach a billing account and budget alerts, then deploy the already-written functions:

```powershell
firebase deploy --only functions --project antidoomscroller-2026
```

No Android rebuild is needed after the functions deploy ΓÇö the live APK already points at the right project and region. Until Functions are deployed, real account sign-in works but starting/joining a household fails with a backend-unavailable error; use the demo APK to exercise the full flow in the meantime.

The local `app/google-services.json` and `.firebaserc` are gitignored and must never be committed. The Firebase Android API key is a client identifier rather than a server credential, but it is still treated as sensitive and is no longer tracked. Because the config was briefly present in earlier git history, **restrict or rotate that Android API key in Google Cloud Console** (API restrictions: Identity Toolkit, Firestore, FCM; Android app restriction: `com.antidoomscroller` + signing SHA-1) if you want to treat it as compromised. The secret HMAC pepper is created separately in server-only Firestore `_server/config` on first code issuance.

### Google Sign-In setup

- **App flow:** `AuthScreen` shows **Continue with Google** above the email form. It uses AndroidX Credential Manager (`androidx.credentials` 1.6.0 + `com.google.android.libraries.identity.googleid:googleid` 1.1.1) with the web client ID read at runtime from the generated `default_web_client_id` resource. The returned Google ID token is exchanged with `FirebaseAuth.signInWithCredential(GoogleAuthProvider.getCredential(idToken, null))`; existing Firestore/role logic is unchanged. Google creates the Auth user on first sign-in; no separate sign-up step is needed.
- **No account on the device:** the emulator test (which has no Google account) reached Google Play services and showed *"No Google account is available on this phone. Add one in Android Settings, or use email sign-in."* without crashing. Dismissing the account picker produces no error banner. A real Google-account sign-in still needs to be tested on a phone with a Google account.
- **OAuth consent screen:** `firebase deploy --only auth` enabled Google Sign-In and Firebase created the web client. If a real phone shows *"Access blocked"* / "app is in testing", open Google Cloud Console ΓåÆ APIs & Services ΓåÆ OAuth consent screen for `antidoomscroller-2026`, set the publishing status to **In production** (scopes are only email/profile/openid), or add the test Gmail addresses under **Test users**. This is a Google Cloud console step not exposed through the Firebase CLI/MCP used here.
- **Local development keystore (not committed):** the Android SHA-1/SHA-256 fingerprints registered on the Firebase app belong to `keystore/antidoom-debug.keystore` on this developer machine. **`keystore/` is gitignored; the file is not in the repository or its history.** A fresh clone has no keystore; generate your own debug/release key, register its SHA-1 in Firebase (or use the CI release-signing secrets) before testing Google Sign-In.
- **No key material in git:** `google-services.json`, `*.keystore`, `*.jks`, `keystore.properties`, `.firebaserc`, service-account JSON and `.env*` are gitignored. CI obtains the Firebase config and release key from encrypted GitHub Actions secrets; never commit them or paste them into workflow files.
- **iOS/web or other Google accounts:** not in scope. Google Sign-In on Android requires Google Play services.

---

## GitHub Actions - release APK

Workflow: [`.github/workflows/release.yml`](.github/workflows/release.yml).

**No Firebase config, API key, keystore, or password is stored in git.** The workflow requires five encrypted repository secrets under **GitHub -> Settings -> Secrets and variables -> Actions**:

| Secret | Value |
| --- | --- |
| `GOOGLE_SERVICES_JSON` | Full contents of your local `app/google-services.json` (the file containing the Firebase Android API key) |
| `ANDROID_KEYSTORE_BASE64` | Base64 encoding of the production release keystore (`.jks`) |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore password |
| `ANDROID_KEY_ALIAS` | Key alias inside the keystore |
| `ANDROID_KEY_PASSWORD` | Key password |

If any of the five is missing, the job fails early at **Validate required repository secrets** with the missing names. This is intentional: the workflow must never publish a debug-signed or unconfigured APK as a release. Fork pull requests are skipped because GitHub does not expose secrets to them.

| Trigger | What happens |
| --- | --- |
| Push to `main` / `master` | Tests + signed release build; uploads APK + SHA-256 as the `AntiDoomscroller-release-apk` artifact |
| Pull request from a branch in this repo | Same test + release build; artifact uploaded for the PR run |
| Manual **Run workflow** (`workflow_dispatch`) | Same as a branch push |
| Tag `v*` (e.g. `v0.2.0`) | Same build, then creates/updates a **GitHub Release** with the APK and checksum attached |

What the workflow does:

1. Checks out the repo, then sets up Temurin JDK 21, the Android SDK, `platforms;android-37.0`, `build-tools;36.0.0` and `platform-tools`.
2. Validates that all five secrets exist; fails with an explicit error listing any missing names.
3. Writes `GOOGLE_SERVICES_JSON` to `app/google-services.json` in the ephemeral runner workspace only. It parses the JSON and asserts `project_id == antidoomscroller-2026` and package `com.antidoomscroller`, so a wrong project/package fails before building.
4. Decodes `ANDROID_KEYSTORE_BASE64` into `$RUNNER_TEMP/release.keystore` (runner temp, never committed), exports `ANDROID_KEYSTORE_PATH`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD` to Gradle, and signs the release build with that key.
5. Runs `./gradlew :app:testDebugUnitTest :app:assembleRelease --no-daemon`.
6. Copies `app-release.apk` to `dist/AntiDoomscroller-release.apk`, writes a `.sha256`, and uploads both as artifact `AntiDoomscroller-release-apk` with `actions/upload-artifact@v7` (30-day retention).
7. On `v*` tags, attaches the APK and checksum to a GitHub Release with `softprops/action-gh-release@v3`.

The workflow pins current action majors: `actions/checkout@v7`, `actions/setup-java@v6`, `android-actions/setup-android@v4`, `actions/upload-artifact@v7`, `softprops/action-gh-release@v3`.

### Add the five secrets

Create (or locate) a release keystore **outside** version control. The repo's `.gitignore` blocks `keystore/`, `*.jks`, `*.keystore` and `keystore.properties`; double-check with `git status --ignored` and `git ls-files` before pushing.

```powershell
# one-time keystore creation; keystore/ is gitignored. Use strong passwords and keep them in a password manager.
& 'C:\Program Files\Android\Android Studio\jbr\bin\keytool.exe' -genkeypair -v `
  -keystore 'keystore\release.jks' -alias antidoom -keyalg RSA -keysize 4096 -validity 10000

# Base64 for the ANDROID_KEYSTORE_BASE64 secret
[Convert]::ToBase64String([IO.File]::ReadAllBytes('keystore\release.jks')) | Set-Clipboard

# SHA fingerprints to register in Firebase -> Project settings -> Your apps -> Add fingerprint
& 'C:\Program Files\Android\Android Studio\jbr\bin\keytool.exe' -list -v `
  -keystore 'keystore\release.jks' -alias antidoom | Select-String 'SHA1:|SHA256:'
```

Then, in GitHub -> the repository -> **Settings -> Secrets and variables -> Actions**, add:
- `GOOGLE_SERVICES_JSON`: paste the full JSON from the local `app/google-services.json`.
- `ANDROID_KEYSTORE_BASE64`: paste the Base64 string copied above (one line, no `data:` prefix).
- `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`: the keystore values.

Also register the release keystore's **SHA-1 and SHA-256** on the Firebase Android app (`com.antidoomscroller`); otherwise Google Sign-In will fail in the release APK with a developer error. Once secrets are saved, run the workflow via **Actions -> Build Release APK -> Run workflow** (or push a commit).

Local production-signed build with the same inputs:

```powershell
$env:ANDROID_KEYSTORE_PATH = (Resolve-Path 'keystore\release.jks').Path
$env:ANDROID_KEYSTORE_PASSWORD = '...'
$env:ANDROID_KEY_ALIAS = 'antidoom'
$env:ANDROID_KEY_PASSWORD = '...'
.\gradlew.bat :app:testDebugUnitTest :app:assembleRelease
```

**Current verification status:** three earlier GitHub runs (`51648612279`, `51649297011`, `51649787788`) passed while the workflow used the now-removed committed config/debug keystore; those commits were rewritten out of `main` when the secrets were scrubbed. The rewritten, secret-only workflow has **not yet run on GitHub** because the five repository secrets are not configured here. Its YAML is validated, and the same signing-input path (env vars + local config, `testDebugUnitTest assembleRelease`) was run and installed successfully on the API 37 emulator before rewriting. If secrets are missing on the next run, the job will fail early with the explicit missing-secret message described above.

---
## Go live with Firebase (reference for a fresh project)

The project created for this app is already configured as above. These steps document how it was set up and what to do for another project (for example, separate dev/prod projects).

### 1. Create the Firebase project and Android app

1. In the [Firebase console](https://console.firebase.google.com/) create a project.
2. Add an **Android app** with package name `com.antidoomscroller`.
3. Download `google-services.json` and place it at `app/google-services.json`.
4. In **Build ΓåÆ Authentication ΓåÆ Sign-in method**, enable **Email/Password** and **Google**. After Google is enabled, re-download `google-services.json` so it contains the web OAuth client (`default_web_client_id`).
5. Register your signing certificate SHA-1 (and SHA-256) on the Android app: Firebase console -> Project settings -> Your apps -> Add fingerprint, or `firebase apps:android:sha:create <APP_ID> <SHA1>`. The local development keystore fingerprints are registered on this project; your own release keystore must be registered separately.
6. In **Build ΓåÆ Firestore Database**, create a database (production mode; location close to you). Deploying rules is covered below.
7. Check the Google Cloud **OAuth consent screen** for the project; publish it (or add test users) if Google blocks real sign-ins while the app is in testing.
8. Cloud Messaging is enabled by default. For real push notifications, the phone needs Google Play services; without them, requests/grants still sync live while AntiDoomscroller is open, but background push won't arrive.
9. Cloud Functions for Firebase requires the **Blaze** plan. Usage at two-person scale normally stays within the free allowances, but a billing account must be attached.

### 2. Deploy backend and rules

Install the Firebase CLI and Node 22+:

```powershell
npm install -g firebase-tools
firebase login
cd C:\Users\dines\Documents\AntiDoomscroller
firebase use --add          # pick your project and an alias
cd functions
npm install
npm run build
cd ..
firebase deploy --only auth,firestore:rules,firestore:indexes
firebase deploy --only functions        # requires Blaze
```

The auth provider config lives under `"auth"` in `firebase.json` and is applied by `firebase deploy --only auth` (this is the step that actually enables Email/Password and Google Sign-In).

- Functions deploy to `asia-south1` (Mumbai). This is set in two places: `setGlobalOptions({ region: "asia-south1" })` in `functions/src/index.ts` and `AppRepository.REGION` in the Android app. Change both if you prefer another region, then rebuild and redeploy.
- `functions/src/index.ts` is intentionally the only writer to policy, grants, codes and usage. The admin SDK bypasses Firestore rules, which deny every client write.
- `_server/config` is auto-created on the first `issueCode` call and holds a random HMAC pepper used only to hash unlock codes. It is server-only. For a production deployment you can move it to Secret Manager/`defineSecret` instead; no client changes are needed.
- App Check is **not** enforced by default so local testing isn't blocked. Before sharing a public build, register an Android App Check provider, add the App Check SDK, and set `enforceAppCheck: true` on the callable options (or globally via `setGlobalOptions({ enforceAppCheck: true })`). Note that a focus user's callable requests are already authenticated and role-checked; App Check is defense in depth.
- No composite Firestore indexes are required. The client queries only single-field constraints (`array-contains`, `orderBy`, `limit`). Deploy `firestore.indexes.json` even though it is empty.

### 3. Build the live APK

With `app/google-services.json` in place:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
.\gradlew.bat :app:assembleDebug
```

The Google Services plugin generates the Firebase config resources (including `default_web_client_id`), so `FirebaseApp.getApps()` finds the default app and the Google/email sign-in UI appears instead of the demo-only notice.

For a release build:

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleRelease
# output: app\build\outputs\apk\release\app-release.apk
```

- Release signing is configured through environment variables: `ANDROID_KEYSTORE_PATH`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`. `app/build.gradle.kts` picks that keystore automatically. Register its SHA-1/SHA-256 in Firebase first so Google Sign-In works in that APK.
- If those variables are not set, a local `assembleRelease` falls back to debug signing (usable for local testing only; not for distribution). The GitHub Actions workflow **requires** the four signing secrets plus `GOOGLE_SERVICES_JSON` and never falls back to a debug-signed release; see [GitHub Actions - release APK](#github-actions--release-apk).
- The GitHub Actions workflow builds the production-signed release APK from secrets; see [GitHub Actions - release APK](#github-actions--release-apk).

### 4. Test the live flow on two phones

1. Phone A: sign in with Google or email, **Create household ΓåÆ Focus user**. Copy the invite code or share it.
2. Phone B: sign in with a second Google/email account, **Join with a code**, enter the code. Phone B becomes the partner automatically.
3. Phone A: pick apps, then open **Protection** and enable Usage access + Accessibility.
4. Phone B: set a short cap on one proposed app and check that **Protection active** appears on Limits (heartbeat arrives within about 20 seconds; usage within about 10 seconds while protection is running).
5. On Phone A open the limited app until the cap (for a fast test use a 1-minute cap). Then request time.
6. Phone B should get an FCM alert / see the request under **Requests**. Grant remotely or generate a code.
7. Phone A should see the grant/code.

---

## Managed Device Owner mode

Use a spare/test phone you control. Device Owner **cannot** be set on a phone that already has accounts or is otherwise provisioned; typically you factory reset it, skip adding a Google account during setup (so no Play Store/FCM unless you add one after provisioning), then provision. For a personal daily driver, overlay mode is the practical choice; Device Owner is for a dedicated focus phone or a freshly reset device.

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
adb shell dpm set-device-owner com.antidoomscroller/com.antidoomscroller.admin.FocusDeviceAdminReceiver
```

- The APK you provision must be the same signing key as the installed build; if you reinstall with a different key, uninstall/re-provision.
- Open the app as the **Focus user**. Protection should show **Managed Device Owner engine**. The foreground app is still detected by the AccessibilityService for usage counting; the difference is that blocking uses `setPackagesSuspended` and does not need the overlay most of the time.
- If Device Owner suspension fails for a particular app, that app falls back to the overlay block screen. The partner's health card shows the engine from the heartbeat.
- **Disable managed mode:** Protection ΓåÆ **Disable managed modeΓÇª** (calls `clearDeviceOwnerApp` after confirmation, un-suspending apps). This is a debug/personal-build convenience; a production MDM should use proper deprovisioning.
- After provisioning, enabling Accessibility still needs to be done on the device (Settings ΓåÆ Accessibility). Setting it via `adb shell settings put` is possible on a test device but not assumed by the app.
- The Device Owner flow is implemented but was not exercised on a provisioned physical device in this workspace; treat that as the first verification item when you provision your test phone.

---

## How the backend works

### Callable functions (all `asia-south1`, App Check off by default)

| Function | Caller | What it does |
| --- | --- | --- |
| `createHousehold` | any signed-in user | Creates household, assigns creator role, creates a single-use 6-char invite code (24 h expiry), household index. |
| `joinHousehold` | non-member | Consumes invite code, fills the open role slot, sets display name, single-use invite. |
| `rotateInvite` | member before both joined | Replaces the invite code and invalidates the old one. |
| `proposeApp` | focus | Adds/updates an *inactive* proposal. If partner already activated the app, only the label refreshes; cap and active state are untouched. |
| `removeProposedApp` | focus | Removes a limit **only while inactive**. An active cap cannot be removed by the focus user. |
| `setLimit` / `removeLimit` | partner | Activates, edits or removes the cap (1ΓÇô1440 min). |
| `requestUnlock` | focus | Requires an active cap; one open request per app (hidden pointer avoids composite indexes); 2 h request lifetime; alerts partner. |
| `issueCode` | partner | For a pending/open request: generates a fresh 6-digit code, stores HMAC-SHA256 hash + 5-min expiry, overwrites/invalidates any previous code, alerts focus that a code is ready (no code in push). Plaintext returns only in this response. |
| `remoteGrant` | partner | Adds time directly, either against an open request or proactively for any active app cap. No code is generated. Creates the grant and resolves the request if present. |
| `redeemCode` | focus | Transaction verifies partner-issued hash, expiry, single use, remaining attempts (5) and per-user failure rate (12 failures / 15 min), then creates an additive grant. |
| `denyRequest` / `cancelRequest` | partner / focus | Closes an open request and destroys any active code. |
| `heartbeat` | focus | Stores protection health on the focus device doc (readable by household) and FCM token privately (server-only). Returns server time. |
| `registerDevice` | either role | Stores the caller's FCM token privately so unlocks/requests can alert them while the app is backgrounded. |
| `syncUsage` | focus | Publishes today's per-app usage snapshot for partner views. Validates app names, 0ΓÇô24 h range, and only recent household-timezone day keys. |
| `syncClock` | any signed-in | Returns server epoch time for trusted-clock anchoring. |

### Unlock code properties

- 6 random digits from `crypto.randomInt(0, 1_000_000)`; generated server-side per request.
- Stored only as `HMAC-SHA256(pepper, householdId:requestId:code)` in `households/{id}/privateCodes/{requestId}` ΓÇö no client rule allows reading or writing that collection.
- TTL **5 minutes**; single use; max **5 attempts** per code; after attempts are exhausted the request returns to `PENDING` so the partner can issue a new code or remote-unlock.
- Per-user failure limit: **12 failed attempts / 15 minutes** across requests, then `resource-exhausted`.
- Regenerating a code overwrites the stored hash, so the previous code stops working immediately.
- Focus can only redeem against their own request in their own household; all role checks are server-side and use membership/role fields read in the transaction.
- FCM payloads never contain a code or hash. Notifications from server contain only `type`, `title`, `body`, all safe to display on a lock screen (e.g. "Your unlock code is ready"). Local notification code is in `messaging/FocusMessagingService.kt`.
- Request documents readable by household members contain status, grant size, and code expiry timestamps but never the code or hash.

### Remote unlock

- Partner-only. Available from **Requests ΓåÆ Respond with time** or proactively from **Limits ΓåÆ Remote unlock** on any active app.
- Creates a normal grant in `households/{id}/grants` with `source: "remote"`; the focus device's live Firestore listener updates its cached grants within moments, and the enforcement loop un-suspends / removes the overlay on its next 500 ms tick.
- If the focus phone is offline, the grant is stored on the server and applies on its next sync. Remote unlock is *not* an SMS/USSD or offline command.
- The same `5 / 15 / 30 / 60 / rest of day` choices apply. Remote and code grants stack additively for the current day.

### Firestore layout and rules

```
households/{hid}
  name, focusUid, partnerUid, focusName, partnerName, memberUids, timezone,
  inviteCode, inviteExpiresAt, policyVersion, focusDeviceId, createdAt, updatedAt
  limits/{packageName}            readable by members, server-write only
  unlockRequests/{requestId}      readable by members, no code material
  grants/{grantId}                readable by members, server-write only
  usage/{dayKey}                  readable by members, server-write only
  devices/{deviceId}              protection health; readable by members, server-write only
  openRequests/{packageName}      server-only hidden dedupe pointer
  privateCodes/{requestId}        server-only code hashes
  privateTokens/{deviceId}        server-only FCM tokens

inviteCodes/{code}                server-only
_userHouseholds/{uid}             server-only membership index
_rateLimits/{uid}                 server-only failed-attempt counters
_server/config                    server-only HMAC pepper
```

Rules: household doc readable only if `request.auth.uid in resource.data.memberUids`; nested collections readable only to members via parent lookup; every write denied; all secret collections and unlisted paths denied. Reads are live snapshot listeners, so partner requests, codes-ready status, grants and usage appear without polling.

### Time and day-boundary handling

- Household timezone is fixed at household creation; daily reset is at midnight in that timezone. The focus phone never switches the reset timezone by changing its local timezone.
- `TrustedClock` anchors to server time (from callable responses and `syncClock`) and advances with `SystemClock.elapsedRealtime()` while booted, so changing the device wall clock does not create extra time.
- After a reboot while offline, the clock falls back to wall time but never earlier than the last server anchor; `LocalStore.ensureDay` only moves forward and ignores backward day keys, so setting the clock back cannot reopen a spent allowance. Offline reboots are flagged as less certain in code comments; for strict time assurance keep the phone online around midnight.
- Usage is cached in SharedPreferences (`focus_local_store`) every second while ticking and written on screen-off / block / day rollover so enforcement survives process restarts and app closure. System usage-access totals are deliberately not used as the source of truth to avoid double-counting; if the accessibility service is killed, counting pauses until it is re-bound (which the partner sees via health/usage not updating).
- Usage counting only accumulates when the limited app is the tracked foreground package, the screen is interactive and the keyguard is not showing. Time on the block screen itself is not counted.
- The overlay is removed on screen-off without forgetting the underlying app, so locking and unlocking the phone while on a blocked app re-shows the block screen instead of allowing access.
- IME/keyboard and System UI window events are ignored while the block overlay is showing, so pulling the notification shade or opening a keyboard cannot drop the block.

### Known limitations (read before relying on it)

1. **Not a security boundary on a normal install.** A determined focus user can disable Accessibility, force-stop, clear app data, uninstall, use safe mode, or modify the APK. The partner gets health/usage signals when check-ins stop or permissions go off, but the phone cannot prevent those actions without Device Owner. The app is designed for honest accountability, not covert control.
2. **Offline unlock is impossible** (by design: no offline code verification oracle on the focus phone). Limits keep enforcing offline; remote unlocks and code redemption apply when the phone reconnects.
3. **Device Owner provisioning is heavy** and not exercised here on physical hardware. Some OEMs restrict or require additional setup for suspended apps or background activity starts; test on the actual target phone. Overlay start from an AccessibilityService may be blocked on a few vendor ROMs; the block overlay stays usable by pressing Home and opening AntiDoomscroller, and the block screen is also shown by the service itself.
4. **Multiple focus devices per household** aren't supported yet: usage and grants are keyed by household/day, so two focus phones would share one day view while enforcement/grants cache locally on each. The current data model targets one focus phone + one partner phone.
5. **Google Play policy:** using an AccessibilityService to block other apps is not a good fit for a standard Play release. Direct APK/internal distribution (as requested) or Device Owner enterprise deployment fits better.
6. **FCM needs Google Play services and a registered device token.** On de-Googled phones or if notifications are denied, the app still syncs live when open; background unlock alerts won't arrive.
7. **Battery managers** on Xiaomi/Samsung/Oppo/Vivo can kill AccessibilityService if battery optimization isn't disabled. The Protection tab checks and the partner health card warns.
8. **No account deletion / leave-household flow** yet. To reset for testing, clear app data on both devices and delete Firestore docs/Auth users from the console. The backend household index `_userHouseholds/{uid}` has no self-service removal callable.
9. **The demo is not secure.** Both roles and the code hashing run in one app process on one phone, and demo mode resets on process death/re-entry by design.
10. **Not child-safety / covert-monitoring software.** Both people should consent to the setup and know what is shared. The Accessibility disclosure and partner health visibility are intentional.

---

## Security and privacy summary

- Auth: Firebase Email/Password; email verification is not required for the MVP. Add it before opening to untrusted users.
- Authorization: every callable reads household membership and role server-side inside a transaction and checks the expected role; callers cannot grant to another household.
- Secrecy of codes: plaintext only exists in the `issueCode` callable response returned to the authenticated partner (and on their screen with `FLAG_SECURE`). Hash uses a server-side random pepper stored in a rule-protected doc. Notifications and Firestore request docs never include code material.
- Integrity: all client writes are denied. Limits, requests, codes, grants, usage and device health are written by Cloud Functions via Admin SDK. `remoteGrant`, `setLimit`, `removeLimit`, `issueCode`, and `denyRequest` are partner-only; `requestUnlock`, `redeemCode`, `proposeApp`, `removeProposedApp` and `syncUsage` are focus-only.
- Replay/single use: code docs are overwritten on regeneration and deleted after redemption/expiry/denial/cancellation; redeem is a Firestore transaction with `timingSafeEqual` hash comparison, TTL, attempt limit, and user failure rate limit.
- Room for hardening: App Check enforcement, email verification, Firebase Auth MFA for partner accounts, Secret Manager for the pepper/pepper rotation, alerting on rate-limit spikes, and server-side scheduled cleanup of expired `unlockRequests`/`privateCodes`. The backend does not currently rate-limit how often a partner issues codes (a partner can regenerate; each regeneration invalidates the previous code), which is acceptable for the intended two-person trust model.

---

## Developer notes

### Project configuration

- Package/applicationId: `com.antidoomscroller`
- `compileSdk` / `targetSdk`: 37; `minSdk`: 26; Java/Kotlin target: 17
- AGP 9.5.3 with built-in Kotlin; Compose BOM 2026.02.01; Material 3; Firebase BoM 34.19.0
- Google Sign-In: AndroidX Credential Manager 1.6.0 + `com.google.android.libraries.identity.googleid:googleid` 1.1.1 (1.2.x is compiled with Kotlin 2.4 metadata and does not compile under this project's Kotlin 2.2 toolchain)
- Signing: the local development keystore (`keystore/antidoom-debug.keystore`) is gitignored and never committed; CI release signing comes from `ANDROID_*` GitHub Actions secrets, and `google-services.json` comes from the `GOOGLE_SERVICES_JSON` secret
- Cloud Functions: Node 22 engine, TypeScript, `firebase-admin` 13, `firebase-functions` v2
- Fonts: platform sans-serif/sans-serif-black and monospace only (no bundled/download fonts)
- No Hilt/Room/Navigation dependencies ΓÇö the app keeps a small single-module architecture (`AppGraph`, `AppRepository`, `LocalStore`, Compose state) to stay easy to audit.
- `app/src/test/.../PolicyEngineTest.kt` covers exact cap boundaries, additive top-ups, rest-of-day, day/timezone boundaries, cross-app and cross-day isolation, invalid timezone fallback and duration formatting.

### Manual QA checklist

- [x] Demo entry shows setup-incomplete state; app picker lists launchable apps; proposed app appears as waiting.
- [x] Partner limit editor sets a custom 1-minute cap; active limit card shows usage 0 / 1m.
- [x] Usage access + Accessibility enabled; overlay blocks at the cap on an API 37 emulator. Verified exact sequence: 1-minute Clock cap, foreground counting, block screen at ~60 s.
- [x] Demo request -> partner request card -> partner grant sheet -> generated 6-digit code -> focus entry -> redemption -> overlay removed and app usable again. Verified on the emulator (code dialog was screenshot-black due to `FLAG_SECURE`; code read through accessibility UI dump for the test).
- [x] Remote unlock from Partner -> Limits -> Remote unlock: all five choices visible, +30 min applied, focus Today view updated to the new allowance. The request-driven remote-unlock variant shares the same grant/cache path and was reviewed in code; the UI was exercised through the proactive Limits entry.
- [x] Service re-bind recovery: after UiAutomator caused the AccessibilityService to reconnect, UsageStats reconciliation restored the foreground app and the overlay re-appeared (this was a real bug found and fixed during emulator testing).
- [x] `.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug` succeeds and `functions` `npm run build` succeeds.
- [x] Firestore emulator E2E: **76/76** checks pass (see [Backend emulator tests](#backend-emulator-tests-no-firebase-project-needed)).
- [x] Live Firebase setup for `antidoomscroller-2026`: project created, Android app registered, `app/google-services.json` installed, Email/Password auth live-probed with a temporary account (created then deleted), Google Sign-In provider enabled and web OAuth client generated, Firestore `(default)` created in `asia-south1`, rules/indexes deployed, live sign-in screen verified on the emulator.
- [x] Google Sign-In UI and client flow: `default_web_client_id` generated; **Continue with Google** shown in the live auth screen; tapping it on the accountless emulator reaches Google Play services and shows the friendly "No Google account..." message without crashing; cancellation shows no error. Verified in both debug and release builds.
- [x] Release build: `.\gradlew.bat :app:testDebugUnitTest :app:assembleRelease` succeeds, APK is signed with `CN=AntiDoomscroller Debug` (SHA-1/SHA-256 registered in Firebase), installs, and shows the Google/email sign-in screen.
- [x] GitHub Actions workflow validated: YAML parses; with a locally supplied Firebase config and `ANDROID_*` env vars, the same `testDebugUnitTest assembleRelease` tasks pass and install. The earlier GitHub runs passed before the workflow was switched to mandatory repository secrets.
- [ ] Real Google-account sign-in on a physical phone (needs a Google account on the device; if Google shows "Access blocked", publish the OAuth consent screen or add test users).
- [ ] GitHub Actions secret-only workflow run: the five repository secrets (`GOOGLE_SERVICES_JSON`, `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`) are not configured yet. Without them the workflow fails early with an explicit missing-secret message. Earlier green runs (`51648612279`, `51649297011`, `51649787788`) used the now-removed committed config/debug keystore; those commits were rewritten out of `main`.
- [ ] Production release signing: workflow support is in place and the env-var path was tested locally, but no real production key has been added to GitHub secrets or registered in Firebase beyond the local development key.
- [ ] Deploy live Cloud Functions - blocked on enabling Blaze billing (see [Current Firebase project](#current-firebase-project-configured)).
- [ ] Live two-phone household test - after Functions are deployed.
- [ ] Device Owner provisioning/test - requires a provisioned test phone (the managed path is implemented but was not exercised on Device Owner hardware here).
- [ ] OEM background-kill matrix (Pixel/Samsung/Xiaomi/Oppo/Vivo).

---

## Troubleshooting

| Symptom | Fix |
| --- | --- |
| "Live Firebase sync is not configured" even after adding config | Place the file at `app/google-services.json` (not repo root), then rebuild (`.\gradlew.bat :app:assembleDebug`). The Gradle log should no longer skip `google-services`. |
| Callable fails with `NOT_FOUND` or `INTERNAL` | Functions aren't deployed or deployed to another region. Check `firebase deploy --only functions` and that both `functions/src/index.ts` and `AppRepository.REGION` use `asia-south1`. |
| `PERMISSION_DENIED` loading household | Deploy rules: `firebase deploy --only firestore:rules`. Make sure the signed-in UID is in `memberUids` (creator or joined via invite code). Authenticated user with no household should see setup, not a denied listener. |
| Invite code invalid | Codes are single-use, expire after 24 h, and rotate when a new one is generated. Use the latest code from the waiting screen. |
| Google button says "No Google account is available on this phone" | Expected on a device/emulator with no Google account. Add a Google account in Android Settings, or use email sign-in. |
| Google Sign-In says "Access blocked" / app is in testing | Open Google Cloud Console ΓåÆ APIs & Services ΓåÆ OAuth consent screen for `antidoomscroller-2026` and publish the app (**In production**; scopes are email/profile/openid), or add the Gmail address under **Test users**. |
| Google Sign-In fails with DEVELOPER_ERROR / ApiException 10 in a release or CI APK | The signing certificate SHA-1 is not registered on the Firebase Android app. Add it in Firebase Project settings -> Your apps. For CI, use the same release keystore whose fingerprints you registered; the local development key only helps local debug builds. Re-download `google-services.json` if you add a new Android OAuth client. |
| Can't enable Accessibility on a sideloaded APK | App info ΓåÆ three-dot menu ΓåÆ **Allow restricted settings**, then retry. Some OEMs also require disabling "Autostart restrictions" / battery optimization. |
| Usage stays at 0 or doesn't lock | Protection tab should show Usage access Γ£ô and Accessibility Γ£ô. Check battery optimization is unrestricted; reopen the app once after granting permissions. Partner health card reports missing permissions and stale check-ins. |
| No background notification | Grant notifications (Android 13+); keep Google Play services available; open the app once after signing in so the FCM token registers. The data-only push is high priority, not a full-screen intent. |
| App stays suspended after removing Device Owner | Re-run provisioning or clear Device Owner via Protection if available; clearing DO normally un-suspends packages. |
| Emulator/device clock weirdness after tests | Clear app data to wipe `trusted_clock` and `focus_local_store`, then sign in / enter demo again. |

---

## Appendix: API quick reference for future contributors

All callables accept a JSON object as described above and return an object including `serverTime` (epoch ms). `AppRepository.callFunction` passes the current `householdId` and translates `FirebaseFunctionsException.message` directly into UI errors. `AppGraph` wires `LocalStore`, `TrustedClock`, `EnforcementController` and `AppRepository` in `Application.onCreate`. The service and activity share the same process graph; `EnforcementController` is the single 500 ms loop that both enforces and emits block-screen state. `LocalStore` persists `policy`, `grants`, `usage`, and `suspended` sets under `focus_local_store` SharedPreferences; `TrustedClock` uses `trusted_clock` SharedPreferences.

For questions or next steps: the two highest-value additions are (1) a real two-phone test after your Firebase deploy and (2) physical Device Owner validation on your target OEM phone.
