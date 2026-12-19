# PHANTOM

> My phone. My data. My private ecosystem.

PHANTOM is a private Android-powered personal digital command center.
Your phone acts as the server and the data source: it runs an embedded
Ktor web server and hosts a React dashboard you open from your laptop
browser over your private Tailscale network. **No cloud backend stores
personal data.**

## Phase 5 — Password + TOTP login (this release)

- **Remote login for the public route:** log in from any browser with
  the password set in the phone app, plus a 6-digit authenticator
  code when 2FA is on. No phone approval is needed at login — the
  phone just has to be on and online (it is the server). Pairing
  stays as the alternate local path ("Pair this browser instead").
- **Password, hashed only:** PBKDF2-HMAC-SHA256, 210,000 iterations,
  fresh 32-byte salt per password (OWASP 2023). Minimum 12 characters
  enforced, with a live strength checklist (length, upper/lowercase,
  digit, symbol) as guidance — a long passphrase of plain words is
  never rejected for lacking a symbol. The plaintext is never stored
  or logged. Changing the password requires the current one and
  signs out every browser.
- **TOTP 2FA (RFC 6238):** a per-install 160-bit secret, enrolled by
  scanning a QR code (`otpauth://` URI) or typing the manual code
  into any authenticator app; the secret is encrypted at rest with
  AES-256-GCM under an Android Keystore key. Login accepts the
  current code ±1 step (30 s). **10 single-use backup codes** are
  shown once at enrollment and stored hashed; regenerating them
  needs the password. 2FA can only be reset from the phone app,
  with the password — never from the browser.
- **Login endpoint:** `POST /api/v1/auth/login` returns a session
  token (same `ph_` scheme, hash-only storage, 30-day expiry).
  Errors never distinguish a wrong password from a wrong code —
  both are 401 `invalid_login`. If no password is set, login
  returns 403 `password_not_set` and the dashboard points at the
  phone app. `GET /api/v1/auth/login/status` tells the login page
  what is set up (password? 2FA?) so it shows the right fields.
- **Rate limiting:** 5 failed logins (per-IP and per-account) → a
  15-minute lockout (429). The per-account lockout is a deliberate
  trade-off: an attacker can lock the owner out for 15 minutes but
  cannot get in; pairing (which needs the phone in hand) is
  unaffected and stays the owner's way in. Every attempt is
  audit-logged with IP and timestamp — never with a password or code.
- **Security headers** on every HTTP response, including early 401s:
  `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`,
  `Referrer-Policy: no-referrer`, and a Content-Security-Policy
  scoped to the SPA.
- **Sessions** record how they were created (`pairing`, `login`, or
  `backup_code`) and from which IP; the dashboard Sessions card
  shows both, with an amber note on a session signed in with a
  backup code.
- **Room database v5** (migration 4 → 5 adds the
  `security_credentials` and `backup_codes` tables and the session
  origin columns; no data lost).
- **201 JVM unit tests, all passing** (was 149 in Phase 4):
  PBKDF2 hash/verify + policy tests, TOTP tests against the RFC 6238
  vectors (window ±1 accepted, ±2 rejected), login flow tests
  (password setup/change, lockout, backup-code single use, the
  no-enumeration error), and login route tests — plus the migration
  SQL verified against Room's generated schema.
- Dashboard nav unchanged: Overview, Gallery, Search, Files. The
  public relay/tunnel that puts this login page on the internet is
  a **separate workstream** (built by the parent, not this phase) —
  this release is the phone-side auth upgrade only.

## Phase 4 — Smart Search

- **On-device semantic photo search:** describe a photo in words
  ("birthday cake with candles", "screenshot of a train ticket") plus
  an optional date range, and the phone finds it — the query is
  embedded on the phone itself, nothing is sent to any cloud service.
- **Lightweight by design:** Apple MobileCLIP-S0 in ONNX, run with
  ONNX Runtime Android. The model is NOT bundled in the APK — the app
  downloads it once, on demand (~65 MB: fp16 vision 21.8 MB + int8
  text 40.8 MB + tokenizer 2.1 MB), verifies each file's SHA-256
  checksum, and stores it in the app's private files directory.
  The APK grows by only ~17 MB (ORT arm64 native library; the app
  filters to arm64-v8a only).
- **Search index:** the app embeds every photo's 512px thumbnail
  (videos by their thumbnail frame) into 512-float vectors stored in
  Room — 2 KB per photo, ~4 MB for 2,000 photos. Indexing is
  user-triggered ("Build search index"), runs in the foreground
  service with a progress notification, in batches of 25 with yields
  between them; it is resumable after interruption, cancellable, and
  incremental (only new photos after the first pass).
- **Search API:** `GET /api/v1/media/search` (description + date
  range + type, cosine similarity over the stored embeddings, ranked
  results with scores) and `GET /api/v1/search/status` (model + index
  readiness). Honest states: `model_not_ready` (409) when the model
  is not downloaded, `index_empty` when nothing is indexed yet.
- **Dashboard Search page:** description input, date range, type
  filter, results grid reusing the Gallery viewer (click to view,
  download, delete), similarity badges, and an index-status bar.
- **Room database v4** (migration 3 → 4 adds the `media_embeddings`
  table; no data lost).
- **149 JVM unit tests, all passing** (was 105 in Phase 3):
  CLIP tokenizer tests against the real tokenizer.json (vectors from
  the reference Hugging Face implementation), cosine-ranking and
  filter tests, batch-indexing progress/resume/cancel tests, and
  search route tests — plus the migration SQL verified against
  Room's generated schema.
- Dashboard nav: Overview, Gallery, Search, Files — no entries for
  unbuilt modules.

## Phase 3 — Gallery + File Manager

- **Gallery (MediaStore):** photo/video grid with lazy thumbnails,
  viewer with image display and video playback, filters (type, album,
  date range, filename search), sort (newest/oldest/largest),
  download, and delete with confirmation. Respects Android 14
  limited photo access — the dashboard says so when only selected
  photos are visible. Media delete is honest: on Android 11+, if
  Android needs an on-phone confirmation the API says
  `needsConfirmation` and the file stays.
- **File Manager (SAF):** browse folders granted on the phone via the
  system folder picker (persisted across restarts, revocable in the
  app), breadcrumb navigation, image/PDF preview, download, upload
  (drag-and-drop or picker, with an overwrite confirmation),
  new folder, rename, delete with confirmation. Paths are validated
  server-side — no request can escape a granted folder.
- **View tokens:** short-lived (10-minute), single-resource tokens so
  `<img>`/`<video>`/`<iframe>` and anchor downloads can fetch bytes
  without putting the 30-day session token in a URL.
- **HTTP Range streaming** for media and file downloads (video
  seeking, PDF viewing).
- **Room database v3** (migration 2 → 3 adds the `file_roots` table;
  no data lost).
- **105 JVM unit tests, all passing** (was 37 in Phase 2): media/file
  route tests with in-memory fakes, view-token tests, path-validation
  tests, plus a regression test proving unknown API paths still get a
  JSON 404 when the dashboard bundle is present.
- Dashboard nav: Overview, Gallery, Files — no entries for unbuilt
  modules.

## Phase 2 — Security & pairing

- **Bearer token auth on every API endpoint.** Unauthenticated requests
  get 401; the dashboard shows a pairing screen until a session exists.
- **QR-code pairing with on-phone approval:** the phone app shows a QR
  code (dashboard URL + code) and a 6-digit code (single-use, 5-minute
  expiry). The browser submits the code, the phone owner approves, and
  the browser receives a 30-day session token (only its SHA-256 hash is
  stored on the phone).
- **Sessions:** listed in the phone app and on the dashboard; per-browser
  logout and **Revoke all sessions** (emergency control).
- **Rate limiting** on pairing (5 failed attempts → 15-minute lockout)
  and **audit logging** of pairing/session events.
- **Room database v2** (migration 1 → 2 extends `sessions` with
  client-session columns; no data lost).
- **Two Phase 1 fixes:** the battery card now says "75.0% charged"
  (not "used"), and the dashboard address is picked by interface name
  (Tailscale `tailscale0` first, then Wi-Fi LAN) — the phone's
  mobile-data CGNAT address is never shown as a connect address.
- 37 JVM unit tests (auth service, API routes, address selection).

## Phase 1 — Foundation

- Android app (`com.phantom`) with an embedded **Ktor (CIO)** server in a
  foreground service, on **port 8081**.
- `GET /api/v1/status` — server uptime and version.
- `GET /api/v1/device/info` — **real** device data from Android APIs:
  model, Android version, battery %, charging status, internal/shared
  storage. No hardcoded values.
- **Room** database skeleton (`devices`, `sessions`, `audit_logs`) with a
  migration strategy — the server genuinely writes a session row and an
  audit entry on every run.
- Dark-mode **React dashboard** (Overview) served from the app itself,
  with loading, error, and empty states. No dead buttons.
- Debug APK, signed with the preserved debug keystore.

## Repository layout

```
phantom/
├── android-host/          Android Studio project (Kotlin + Ktor + Room)
├── website/               React dashboard (Vite + TypeScript + Tailwind)
├── shared/api-contracts/  API v1 wire contract (TS types + JSON Schema)
├── docs/                  architecture.md, api.md, security.md
└── vm-build/              Offline-build tooling for the build VM only
```

## Setup

### Phone

1. Install **Tailscale** on the phone and on the laptop, signed in to the
   same tailnet, and connect both.
2. Install the PHANTOM APK (see below). If Play Protect blocks the
   install, temporarily turn off Play Protect scanning, install, then
   turn it back on.
3. Open PHANTOM, tap **Start server**, and allow the notification
   permission when asked (the server's persistent notification needs it).
4. **Gallery:** in the app's Photos card, tap **Grant photo access**
   and choose full access, or select specific photos (limited access —
   the Gallery will show only those, and say so). Without photo access
   the Gallery shows a permission-required state.
5. **File Manager:** in the app's Folders card, tap **Add folder** and
   pick a folder in the system picker (e.g. Downloads, Documents).
   The grant persists across restarts; revoke it from the same card.
6. **Smart Search:** in the app's Smart Search card, tap **Download
   search model (~65 MB)** and keep the app open until it finishes
   (one time; each file is checksum-verified). Then tap **Build search
   index** — indexing runs in the foreground service with a progress
   notification, takes a few minutes for a large library, and can be
   paused and resumed. Search needs the server running and photo
   access granted (step 4).
7. **Remote login (needed for the public route):** in the app's
   Remote login card, set a **password** (12+ characters; the app
   shows a strength checklist as you type). Then tap **Set up
   authenticator** and scan the QR code — or type the manual code —
   into any authenticator app (Google Authenticator, Authy, 1Password,
   …), confirm with the 6-digit code it shows, and **save the 10
   backup codes** somewhere safe — they are shown once, and they are
   the only way back in if you lose the authenticator. Until a
   password is set, remote login returns "password not set" and the
   dashboard tells you to set one here. Password login works only
   after this step; pairing (step 3 of Connect) works without it.

### Laptop

Open the address shown in the app, e.g.:

```
http://100.100.100.100:8081
```

(That address is the phone's Tailscale IP; yours will differ. The app
shows the current one, with a Copy button.)

## Build

### Prerequisites

- JDK 17, Android SDK (API 36, build-tools 36.0.0), Gradle 8.13.
- Node.js 20+ and npm for the dashboard.

### 1. Build the dashboard

```bash
cd website
npm install
npm run build
```

### 2. Bundle it into the app

```bash
rm -rf ../android-host/app/src/main/assets/web/*
cp -r dist/* ../android-host/app/src/main/assets/web/
```

(The `assets/web/README.md` note is replaced by the real build output;
keep a copy in the repo root if you want the note back.)

### 3. Build the APK

```bash
cd ../android-host
./gradlew assembleDebug
```

The APK lands at `app/build/outputs/apk/debug/app-debug.apk`.

### Unit tests

```bash
./gradlew :app:testDebugUnitTest
```

The Ktor routes run in-process with a fake device-info provider — no
device or emulator needed.

## Install

```bash
adb install -r android-host/app/build/outputs/apk/debug/app-debug.apk
```

Or copy the APK to the phone and tap it to install. **Signing note:**
debug builds use the preserved debug keystore
(`~/.android/debug.keystore`, backup `~/workspace/phone-bridge/debug.keystore`).
Never generate a new one — a different key forces an uninstall (and
wipes the app's data) before the new APK can install.

## Connect

1. Phone: open PHANTOM → **Start server** (check Tailscale is connected).
2. Laptop: open `http://<phone-tailscale-ip>:8081` in any browser —
   or the public URL, once the relay workstream is live.
3. The first visit shows the **login screen**. Enter the password set
   in the phone app (step 7 of Setup) and, if 2FA is on, the
   6-digit code from your authenticator app — or one of your backup
   codes. The browser is signed in for 30 days; no approval on the
   phone is needed. If no password is set yet, the screen says so
   and points at the phone app.
4. **Pairing (alternate, local only):** tap "Pair this browser
   instead" on the login screen. On the phone, tap **Pair new
   device** — a QR code and a 6-digit code appear. Either scan the
   QR code with another device's camera (it opens the dashboard with
   the code pre-filled) or type the 6 digits into the dashboard,
   then tap **Approve** on the phone. The browser is paired for
   30 days.
5. The Overview dashboard shows live device info, refreshing
   automatically (status every 10 s, device info every 30 s). Use the
   header nav to open **Gallery** (photos/videos), **Search**
   (describe a photo to find it), and **Files** (granted folders).

Same-Wi-Fi fallback (no Tailscale): the app also shows a LAN address
when Tailscale is not connected. Note the fallback path is plain HTTP
on your LAN (see [docs/security.md](docs/security.md) — HTTPS decision);
prefer the Tailscale address when you can.

## Verification checklist (needs the phone)

These can only be verified after installing on the phone:

- [ ] App installs and opens; Start server shows "Server running".
- [ ] Dashboard loads at the Tailscale address and shows the real model
      (e.g. moto g96 5G), Android version, battery %, and storage figures.
- [ ] Battery % changes when the charger is plugged/unplugged.
- [ ] `GET /api/v1/status` and `GET /api/v1/device/info` return 401
      without a token (check from the laptop with curl).
- [ ] Pairing: phone shows a QR code + 6-digit code; entering the code
      in the dashboard shows a pending request on the phone; Approve
      loads the Overview; Deny shows a denial in the dashboard.
- [ ] Wrong code → dashboard shows an error; 5 wrong codes → lockout.
- [ ] Sessions: the paired browser appears in the phone app's "Paired
      browsers" list and in the dashboard's card; Sign out returns to
      the pairing screen; Revoke all signs every browser out.
- [ ] The dashboard address shown in the app is the Tailscale address
      (100.107.x.x on this phone), never the mobile-data address.
- [ ] Battery card says "75.0% charged" (not "used").
- [ ] Stop server → dashboard shows the "Can't reach your phone" error
      state with a working Retry button.
- [ ] Server survives a phone screen-off for a few minutes (foreground
      service). Note the Android 15+ 6-hour daily dataSync quota: after
      hours of runtime the system may stop the service; restart from
      the app.
- [ ] **Gallery:** with photo access granted, the Gallery shows real
      photos/videos with thumbnails; filters (type, album, date,
      search, sort) change the grid; clicking an item opens the viewer
      (image displays, video plays with controls and seeking);
      Download saves the file to the laptop.
- [ ] **Gallery permission states:** with photo access denied, the
      Gallery shows the permission-required message (not an empty
      grid); with limited access, the limited-access banner appears
      and only selected photos show.
- [ ] **Gallery delete:** deleting a photo the PHANTOM app did not
      create may report "needs confirmation on the phone" — the file
      stays, and the dashboard says so (Android 11+ behaviour).
- [ ] **File Manager:** after granting a folder in the app, the Files
      page lists it; browsing subfolders, image/PDF preview, download,
      upload (including the overwrite prompt on a name clash), new
      folder, rename and delete all work; deleting a folder removes
      its contents (with a warning in the dialog).
- [ ] **File Manager, no folders:** with no folder granted, the Files
      page explains how to grant one on the phone.
- [ ] **New endpoints need auth:** `GET /api/v1/media`,
      `GET /api/v1/files/roots` return 401 without a token (curl).
- [ ] **Room v3 upgrade:** the v0.3.0 APK installs over v0.2.0 without
      uninstalling, and paired sessions survive the upgrade.
- [ ] **Smart Search, model download:** in the app's Smart Search card,
      tap Download search model — the progress bar advances to 100%
      and the card says "Search model ready". (One-time ~65 MB
      download from Hugging Face; needs internet on the phone.)
- [ ] **Smart Search, indexing:** tap Build search index (server
      running, photo access granted) — the progress bar and the
      service notification advance, and the card reports the final
      count (e.g. "Index complete: 2111 of 2111 photos indexed").
      Pause and resume works; progress is kept.
- [ ] **Smart Search, real search:** on the laptop, open Search,
      describe one of your own photos ("birthday cake with candles",
      "screenshot of a train ticket") — the photo appears near the
      top of the results with a similarity badge; clicking it opens
      the viewer; Download works. Try a date range too (results
      narrow to that window).
- [ ] **Smart Search states:** with the index empty, the Search page
      says so and points at the phone app (not a blank grid); with
      the model deleted, search reports model_not_ready honestly.
- [ ] **Room v4 upgrade:** the v0.4.0 APK installs over v0.3.0 without
      uninstalling, and paired sessions + folder grants survive the
      upgrade.
- [ ] **Remote login, password setup:** in the app's Remote login
      card, a password shorter than 12 characters is refused; a
      12+ character password is accepted and the card shows "Password
      set". The login page then shows the password form (before
      setup it showed the "not set up yet" guidance).
- [ ] **Remote login, 2FA enrollment:** tap Set up authenticator —
      a QR code and manual code appear; scanning into an
      authenticator app and confirming with its 6-digit code enables
      2FA and shows 10 backup codes once. The login page then asks
      for an authenticator code.
- [ ] **Remote login, real login:** from the laptop, log in with the
      password + authenticator code — the Overview loads, no phone
      approval needed. A wrong password and a wrong code both give
      the same "Invalid password or code" message.
- [ ] **Remote login, backup code:** log in with the password + one
      backup code — it works once; the same code fails the second
      time. The Sessions card marks that session "Signed in with a
      backup code" and shows the sign-in IP.
- [ ] **Remote login, lockout:** 5 wrong logins in a row → the 6th
      is refused with a "try again later" message; after ~15 minutes
      login works again.
- [ ] **Password change + 2FA reset:** changing the password (needs
      the current one) signs out all browsers; resetting 2FA (needs
      the password) turns 2FA off and clears the backup codes.
- [ ] **Room v5 upgrade:** the v0.5.0 APK installs over v0.4.0 without
      uninstalling, and paired sessions + folder grants survive the
      upgrade.

## Known limitations (Phase 5)

- **No HTTPS on the phone itself.** The phone server still serves
  plain HTTP. On the Tailscale path the traffic is encrypted by the
  WireGuard tunnel; on the public route (separate relay workstream)
  TLS is terminated at the relay edge and the relay-to-phone leg
  runs over the tailnet (WireGuard-encrypted). The browser-to-phone
  path is therefore encrypted end to end only in the sense of two
  encrypted legs with the relay in the middle — do not describe it
  as zero-trust. See [docs/security.md](docs/security.md).
- **Android 15+ dataSync quota:** the foreground service may stop by
  itself after ~6 hours of runtime per day; restart from the app.
- **Media delete (Android 11+):** deleting photos/videos another app
  created needs a system confirmation dialog the server cannot show;
  those deletes return `needsConfirmation` and must be done on the
  phone. This is an Android platform limit, not a bug.
- **Limited photo access (Android 14+):** if the user selects only
  some photos, the Gallery shows only those. Full access shows the
  whole library.
- **SAF scope:** the File Manager only sees folders the user granted
  on the phone; it cannot browse the whole filesystem.
- **Smart Search model download:** the ~65 MB model downloads from
  Hugging Face on first use — the phone needs internet for that one
  step. After that, search is fully offline.
- **Smart Search indexing time:** embedding is ~100–200 ms per photo
  on this phone, so a 2,000-photo library takes roughly 5–10 minutes
  for the first pass (batched, resumable, incremental afterwards).
  Indexing runs while the server is up; stopping the server pauses
  the job at the next batch boundary.
- **Smart Search quality:** MobileCLIP-S0 is a small model (deliberate
  — it is what makes the feature lightweight). It ranks the right
  photo near the top for clear descriptions, but fine-grained
  distinctions ("the red mug" vs "the blue mug") and text inside
  images are less reliable than a large model would be. Scores are
  shown so the user can judge.
- **arm64 only:** the APK ships only the arm64-v8a ONNX Runtime
  library (the user's phone is arm64). It will not install on
  32-bit ARM or x86 devices.
- No audit-log viewer UI yet (events are recorded in Room; viewing is
  a later phase).
- The dashboard is Overview + Gallery + Search + Files. Contacts,
  WhatsApp, SMS/calls, and screen sharing are later phases.

## Roadmap

- **Phase 1 — Foundation:** server, status + device-info API, Room
  skeleton, Overview dashboard.
- **Phase 2 — Security & Settings:** token auth + QR
  pairing, audit log viewer, settings.
- **Phase 3 — Gallery + File Manager:** photo/video browsing,
  thumbnails, download, honest delete; SAF file manager with preview,
  upload, mkdir/rename/delete.
- **Phase 4 — Smart Search (this release):** on-device semantic photo
  search — MobileCLIP-S0 (ONNX, downloaded once with checksum
  verification) runs on the phone, indexes photos into embeddings
  stored in Room, and the dashboard Search page takes a
  natural-language description plus an optional date range and
  returns the closest matching photos to view/download. Everything
  stays on-device.
- **Phase 5 — Password + TOTP login (this release):** remote login
  for the public route — password (PBKDF2) + authenticator 2FA with
  backup codes, rate-limited login endpoint, security headers,
  sessions with origin info. The public relay/tunnel is a separate
  workstream, not this phase.
- **Next modules** (original roadmap order; release numbering has
  diverged from the module-phase numbering — the phases below are
  the next releases, not "Phase 6/7/8" in the old scheme):
  - **Notifications & WhatsApp inbox** (notification events only —
    no chat history, no decryption).
  - **Contacts, Calls & SMS** (subject to Android/Play restrictions).
  - **Device Control & Screen Sharing** (consent-based).

## Docs

- [docs/architecture.md](docs/architecture.md) — system design, Room
  design, roadmap.
- [docs/api.md](docs/api.md) — API v1 reference.
- [docs/security.md](docs/security.md) — threat model and the auth plan.
