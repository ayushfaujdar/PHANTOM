# PHANTOM — Architecture

> My phone. My data. My private ecosystem.

PHANTOM is a personal digital command center. The Android phone is both
the server and the data source: it runs an embedded Ktor web server and
serves a React dashboard to the owner's laptop browser over a private
Tailscale network. **No cloud backend stores personal data.** The only
network path is the owner's own tailnet (or, as a fallback, the same
Wi-Fi LAN) — plus, from Phase 5, a public relay route (a separate
workstream) that bridges any browser to the phone over the tailnet; the
phone itself never listens on a public socket.

## System overview

```
┌───────────────────────────── Android phone ─────────────────────────────┐
│                                                                          │
│  PHANTOM app (com.phantom)                                               │
│  ┌────────────────────────────────────────────────────────────────────┐  │
│  │  PhantomService (foreground, dataSync)                             │  │
│  │  ┌──────────────────────────────────────────────────────────────┐  │  │
│  │  │  Ktor (CIO) embedded server — port 8081                      │  │  │
│  │  │  • /api/v1/*  JSON API (kotlinx.serialization)               │  │  │
│  │  │  • /*        React dashboard from assets/web/ (SPA fallback) │  │  │
│  │  └──────────────────────────────────────────────────────────────┘  │  │
│  │        │                    │                    │                 │  │
│  │  DeviceInfoProvider   Room database      AssetManager (web bundle) │  │
│  │  (Build, BatteryManager,    (phantom.db)                           │  │
│  │   StatFs, StorageStatsManager)                                     │  │
│  │        │                    │                                      │  │
│  │  MediaRepository    FileRepository (SAF)   ViewTokenService        │  │
│  │  (MediaStore)       (DocumentFile)         (in-memory view tokens) │  │
│  └────────────────────────────────────────────────────────────────────┘  │
│                                                                          │
│  MainActivity — Compose control panel: Start/Stop, dashboard address     │
└──────────────────────────────────────────────────────────────────────────┘
                                    │
              Tailscale (100.64.0.0/10, private tailnet)
                                    │
┌───────────────────────────── Laptop browser ────────────────────────────┐
│  React + Vite + TypeScript + Tailwind dashboard (dark mode)              │
│  http://<phone-tailscale-ip>:8081  — same-origin API calls, no CORS       │
└──────────────────────────────────────────────────────────────────────────┘
```

## Monorepo layout

| Path | Contents |
| --- | --- |
| `android-host/` | Android Studio project: the Kotlin app + Ktor server + Room |
| `website/` | React dashboard (Vite + TypeScript + Tailwind) |
| `shared/api-contracts/` | API v1 wire contract: `api-v1.ts` (types) and `api-v1.schema.json` (JSON Schema) |
| `docs/` | Architecture (this file), API reference, security model |
| `vm-build/` | Offline-build tooling for this VM only (dependency fetcher) |

## Android host

- **Language/stack:** Kotlin, Ktor 2.3.12 (CIO engine), Room 2.6.1,
  kotlinx-serialization, Jetpack Compose (Material3) for the control panel,
  ZXing core 3.5.3 (QR codes for pairing, pure Java).
- **Package:** `com.phantom`. `minSdk 28`, `targetSdk 36`.
- **Server port 8081.** Deliberate: the earlier Muse Bridge app already
  uses 8080 on this phone, and PHANTOM must run alongside it.
- **Foreground service** (`PhantomService`, type `dataSync`) owns the
  server lifecycle and shows a persistent notification with a Stop action.
  Android 15+ gives dataSync services a **6-hour daily runtime quota**;
  after that the system may stop the service and the user restarts it
  from the app. This is an Android platform limit, not a bug.
- **Device data:** `DeviceInfoProvider` is an interface. The production
  implementation reads real Android APIs at request time (nothing cached,
  nothing hardcoded). JVM unit tests inject a fake so the Ktor routes run
  in-process via `testApplication` with no device.
- **Static site serving:** the compiled React build lives in
  `app/src/main/assets/web/`. Ktor serves it through a custom route
  reading `AssetManager` (`staticResources` does not work with Android
  assets). Exact asset matches win; anything else falls back to
  `index.html` so the SPA router can take over. Unknown `/api/*` paths
  return JSON 404s instead of the SPA fallback.
- **404s are answered by a route, not StatusPages (Phase 3 fix):**
  Ktor's StatusPages `status(404)` handler fires for EVERY 404
  response — including ones a route already answered with a specific
  body (e.g. the file lister's `root_not_found`) — and replaces that
  body with the generic one. So there is deliberately no
  `status(404)` handler; instead a catch-all `route("{...}")` at the
  end of `route("/api/v1")` answers unknown API paths (any method)
  with the JSON 404, and only fires when no real route matched. (This
  also fixed a production gap: without it, an unknown `/api/*` GET
  fell through to the SPA wildcard and got `index.html`.) A test with
  a fake web bundle pins this: unknown API path → JSON 404, `/` →
  index.html.
- **JSON encoding:** `encodeDefaults = true` on the server's Json, so
  every field declared in the shared contract is always present on
  the wire — including `false`/`null` defaults such as
  `MediaDeleteResponse.needsConfirmation`. (Without it, kotlinx
  omitted defaulted fields and the dashboard's required-field reads
  broke.)
- **Startup ordering:** the service writes one `sessions` row and an
  audit-log entry per server run, so the database is genuinely exercised
  from Phase 1.
- **Authentication (Phase 2):** `AuthService` (package `com.phantom.auth`)
  owns pairing codes, session tokens, rate limiting and audit logging.
  It is a process-wide singleton held by `PhantomApp`, shared by the
  Ktor server (via `PhantomService`) and the control panel
  (`MainActivity`), so a pairing request created by the server is visible
  to the UI for approval. Persistence goes through the `AuthStore`
  interface — Room in production, in-memory in JVM unit tests. Pairing
  codes and pending requests live in memory only (they expire within
  minutes); sessions are durable in Room. The Ktor module enforces auth
  with an application-level interceptor on `/api/*` (except the two
  pairing endpoints); the validated session is passed to handlers via a
  call attribute.
- **Password + TOTP login (Phase 5):** `AuthService` also owns the
  remote login. Passwords are hashed with PBKDF2-HMAC-SHA256
  (210,000 iterations, `PasswordHasher`, built-in crypto only — no new
  dependency) and stored in the `security_credentials` table; the TOTP
  secret (160-bit `SecureRandom`, RFC 6238, `Totp`) is encrypted with
  AES-256-GCM under an Android Keystore key (`SecretProtector`,
  `KeystoreSecretProtector`; the key has no user-auth requirement so
  the server can verify codes while the phone is locked) and the
  ciphertext stored alongside; backup codes are SHA-256-hashed rows
  in `backup_codes` (single-use via an atomic conditional update).
  The pending enrollment secret lives in memory only until confirmed.
  Login failures are rate-limited per-IP and per-account (separate
  counters from pairing). The Ktor module adds a security-headers
  intercept registered before the auth intercept, so early 401s
  carry the headers too. The public login/status endpoints join the
  pairing endpoints in `PUBLIC_API_PATHS`.
- **Address display (Phase 2 fix):** `NetworkUtils` selects the Tailscale
  address by interface NAME (`tailscale0`), not by the CGNAT range —
  Phase 1's range-only check picked the phone's mobile-data CGNAT
  address (100.100.100.200) as the "dashboard address". The same-Wi-Fi
  fallback is an RFC1918 private address (preferring wlan0). A CGNAT
  address is never shown as a connect address.
- **Gallery (Phase 3):** `MediaRepository` is an interface (production:
  `AndroidMediaRepository` over MediaStore; JVM tests: a fake). It
  queries the Images and Video collections, merges, filters and sorts
  in memory (no SQL sort/LIMIT — the two collections cannot be sorted
  together in one query), and returns `MediaItem` metadata plus
  streams. Thumbnails use `ContentResolver.loadThumbnail` (~512px
  JPEG); on API 28 the fallback decodes a scaled bitmap. Delete maps
  Android 11+'s `RecoverableSecurityException` to an honest
  `needs_confirmation` result instead of claiming success. Permission
  state (full / limited / denied) is reported with every list, so the
  dashboard can say when only selected photos are visible.
- **File Manager (Phase 3):** `FileRepository` is an interface
  (production: `SafFileRepository` over the Storage Access Framework;
  JVM tests: an in-memory fake). Granted folders are persisted URI
  permissions plus Room rows (`file_roots`). Paths are validated by
  the pure `FilePaths` helper (rejects `..`, `.`, empty segments,
  leading `/`, backslashes, NUL) and resolved by walking SAF document
  children by name, so traversal out of a granted root is structurally
  impossible. The raw SAF URI of a root is never exposed by the API.
- **View tokens (Phase 3):** `ViewTokenService` mints short-lived
  (10-minute), single-resource tokens (`vt_` + base64url, SHA-256 hash
  stored in memory only) so `<img>`/`<video>`/`<iframe>` elements and
  anchor downloads — which cannot send an Authorization header — can
  fetch bytes. The auth interceptor accepts `?t=` only on the
  thumb/stream/download paths; the 30-day session token never appears
  in a URL.
- **Streaming (Phase 3):** media stream and file download share a
  `respondStream` helper with single-range HTTP Range support
  (206 / 416), `Accept-Ranges: bytes`, and inline/attachment
  `Content-Disposition`. The stream is always closed, even on failure.
- **Smart Search (Phase 4):** the `com.phantom.search` package runs a
  small CLIP-style model on the phone (see the Room section below for
  the model choice and the comparison). `Embedder` is an interface
  (production: `OnnxEmbedder` over ONNX Runtime Android; JVM tests: a
  fake returning preset vectors). `ClipTokenizer` is a pure-Kotlin
  byte-level BPE tokenizer for the model, verified against the
  reference Hugging Face implementation (test vectors in
  `ClipTokenizerTest`). `ModelManager` downloads the model once, on
  demand, from Hugging Face with per-file SHA-256 verification, into
  the app's private files dir — the model is never bundled in the APK.
  `SearchIndexer` builds the embedding index in the foreground
  service's scope (batches of 25, resumable, cancellable,
  incremental), and `RoomSearchService` answers queries with a linear
  cosine scan over the stored embeddings. Inference is serialised
  through one Mutex and runs on Dispatchers.Default, never on a Ktor
  thread. The APK ships only the arm64-v8a ORT native library
  (`abiFilters`) — the user's phone is arm64.

## React dashboard

- **Stack:** React 18 + Vite 5 + TypeScript + Tailwind 3, dark mode only
  (black/charcoal, glassmorphism cards).
- **Build:** `vite build` outputs to `website/dist/`; the output is
  copied into `android-host/app/src/main/assets/web/` before the APK
  build. `base: './'` keeps asset references relative so the bundle works
  on any host/port.
- **API access:** same-origin relative calls (`/api/v1/...`), no CORS in
  production. `useApi` polls status every 10 s and device info every 30 s;
  a transient poll failure keeps the last good data visible with a
  warning banner. Loading, error (with working Retry), and empty states
  are all implemented; there are no dead buttons.
- **Auth gating (Phase 2, login in Phase 5):** the app validates its
  stored token on load (`GET /api/v1/status`); with no token or a 401
  it shows the login screen (`LoginScreen`: password + authenticator
  code, or pairing as an alternate — 6-digit code entry, or `?pair=`
  pre-fill from a QR scan, then approval polling). The login screen
  first asks `GET /api/v1/auth/login/status` what is set up, so it
  shows the password form only when a password exists and the
  authenticator field only when 2FA is on. A 401 from any later poll
  drops back to the login screen. The header has a Sign out button,
  and the Overview page carries a Sessions card (session list with
  origin + sign-in IP, revoke all). The token lives in localStorage;
  the static bundle itself stays public — the API is what enforces
  auth.
- **Navigation (Phase 3):** the header carries a nav with exactly the
  built modules — Overview, Gallery, Files. No entries for unbuilt
  modules (no fake buttons); each is added only when its phase lands.
  Phase 4 adds Search.
- **Gallery (Phase 3):** grid with lazy thumbnails (fetched with the
  session token into blob URLs — `<img>` cannot send an Authorization
  header), filters (type, album, date range, sort, filename search),
  Load-more pagination, and a viewer modal (image or video playback
  via a view-token URL, download, delete with confirmation). Shows a
  distinct permission-required state and a limited-access banner.
- **File Manager (Phase 3):** roots selector, breadcrumb navigation,
  folder/file list, image/PDF preview (inline, via view-token iframe),
  download, upload (drag-and-drop or file picker, with an overwrite
  confirmation on conflict), new folder, rename, delete with
  confirmation. A no-roots-granted state explains how to grant a folder
  on the phone.
- **Smart Search (Phase 4):** a Search page with a description input,
  optional date range and type filter, a status bar (model state,
  index coverage) polled every 5 s, and a results grid reusing the
  Gallery's `ThumbCard`/`MediaViewer` (click to view, download,
  delete) with similarity badges. The model download and index build
  are phone-side actions — the page directs the user to the app's
  Smart Search card when something is missing, and shows distinct
  states for model-not-downloaded, downloading, empty index, indexing
  in progress, no matches, and errors (with Retry).
- **Offline-first:** system font stack only, no CDN fonts or third-party
  scripts — the phone serves the dashboard offline.

## Room database

`phantom.db`, version 5. Stores **metadata and audit records only** —
never copies of media or message content.

| Table | Purpose |
| --- | --- |
| `devices` | Single row for this device (install id, model, first/last seen) |
| `sessions` | Server runs (kind = `server_run`) and browser sessions (kind = `client`, Phase 2: token hash, client label, expiry, last seen, revocation; Phase 5: origin IP + how the session was created) |
| `audit_logs` | Append-only security events (server start/stop, pairing, sessions, rate-limit lockouts) |
| `file_roots` | SAF folders granted on the phone (Phase 3: persisted URI, display name, grant time; unique on URI) |
| `media_embeddings` | Smart Search index (Phase 4: one L2-normalised 512-float embedding per photo, keyed by MediaStore id, plus model version, index time, and denormalised date/type for filtering) |
| `security_credentials` | Single row (Phase 5: PBKDF2 password hash + change time, Keystore-encrypted TOTP secret + enabled flag, last-login time + IP) |
| `backup_codes` | Single-use backup codes (Phase 5: SHA-256 hash as the key, created time, used time — `NULL` until spent) |

**Migration strategy:** every schema change ships a `Migration` and bumps
the version by exactly one; `fallbackToDestructiveMigration()` is never
used (the audit log must survive upgrades). Migrations live in
`database/Migrations.kt`. Migration tests are added once the schema
stabilises. Later phases add tables for contacts, notifications,
WhatsApp notification events, calls, and SMS metadata.

## Smart Search (Phase 4) — model choice and indexing design

The user's requirement: describe a photo in words (what's in it, plus
time/date) and the phone finds it — and the feature must be
**lightweight**. Every decision below follows from that constraint.

### Model comparison (all sizes measured from the public artifacts)

| Model (ONNX, Hugging Face) | Vision | Text | Total |
| --- | --- | --- | --- |
| **MobileCLIP-S0 — CHOSEN** (Xenova/mobileclip_s0): fp16 vision + int8 text | 21.8 MB | 40.8 MB | **62.6 MB** (+ 2.1 MB tokenizer = **64.8 MB**) |
| MobileCLIP-S0, int8 vision + int8 text | 11.3 MB | 40.8 MB | 52.1 MB — **rejected: the int8 vision export is broken** (near-random similarities, verified) |
| MobileCLIP-S0, fp32 pair | 43.4 MB | 161.9 MB | 205.3 MB — too big |
| MobileCLIP-S0, fp16 pair | 21.8 MB | 81.0 MB | 102.8 MB — just over target |
| MobileCLIP-S1, int8 pair | 21.3 MB | 61.1 MB | 82.4 MB |
| SigLIP base, int8 pair (Xenova/siglip-base-patch16-224) | 94.9 MB | 106.3 MB | 201.2 MB — too big |
| CLIP ViT-B/32, int8 pair (Xenova/clip-vit-base-patch32) | 85.0 MB | 61.5 MB | 146.5 MB — too big |

The chosen mix was **verified by experiment** (Python ONNX Runtime,
3 test images, before committing): fp16 vision produces embeddings
identical to fp32 vision (cosine 1.0000); the int8 text model ranks
correctly; the int8 vision model does not (near-random on every pair,
so it is deliberately not used despite being smaller). Correct-class
similarities are ~0.24–0.27 vs ~0.07–0.14 for wrong classes — healthy
margins for a small model.

### Verified preprocessing (do not "fix" this)

- Resize the shortest edge to 256, centre-crop 256×256, rescale to
  [0, 1] **only — no mean/std normalisation**. With CLIP
  normalisation this export's outputs explode (norms ~10^5–10^6) and
  similarities collapse. The preprocessor config confirms
  `do_normalize: false`.
- Neither model graph L2-normalises its output, so the Kotlin code
  normalises every embedding after inference (raw norms: text ~8–11,
  image ~0.9–1.7).
- The tokenizer is the CLIP BPE (vocab 49,408, BOS 49406, EOS 49407,
  77-token context), implemented in pure Kotlin and verified against
  the reference implementation.

### Why it is lightweight

- **Model not bundled:** the ~65 MB model downloads once, on demand,
  with SHA-256 verification, into the app's private files dir. The APK
  itself grows by only ~17 MB (the ONNX Runtime 1.20.0 arm64 native
  library; 1.32.0's would be 36.3 MB for no needed feature, so 1.20.0
  is pinned deliberately, and the app filters to arm64-v8a only —
  without the filter the four ABIs would add ~150 MB).
- **Embeddings are tiny:** 512 floats × 4 bytes = 2 KB per photo.
  2,111 photos ≈ 4.3 MB in Room. No vector database — a few thousand
  photos is a trivial linear scan (~1M multiply-adds per query).
- **Indexing is thrifty:** photos are embedded from their 512px
  thumbnails (one code path for images and videos, low memory, no
  accuracy loss since the model input is 256×256 anyway), in batches
  of 25 with a yield between batches, committed per batch. The job is
  user-triggered, resumable, cancellable, and incremental (only new
  photos after the first pass); embeddings for deleted photos are
  pruned, and a model-version bump drops stale embeddings.
- **Search is cheap:** the query text is embedded once (~50 ms), then
  a linear dot-product scan over L2-normalised vectors (dot = cosine).
  Date/type filters use denormalised columns on the embedding rows, so
  no MediaStore access happens at query time; only the top candidates
  are resolved to full media metadata.

## API

Versioned at `/api/v1/*`. Full reference: [api.md](api.md). The wire
contract is shared between the app and the dashboard via
`shared/api-contracts/` — change the contract first, then both sides.

## Security (summary)

Full model: [security.md](security.md). In short: Phase 2 added Bearer
token auth on every API endpoint (QR pairing with on-phone approval,
30-day sessions in Room, rate limiting, audit logging). Phase 5 added
password + TOTP login for the public route (PBKDF2 password hash,
Keystore-encrypted TOTP secret, single-use backup codes, per-IP and
per-account login lockouts, no-enumeration errors, security headers).
The tailnet path is encrypted by Tailscale's WireGuard tunnel; the
same-Wi-Fi fallback is plain HTTP — documented as a known limitation,
with no TLS on the phone itself yet (see security.md for the honest
HTTPS decision and the public-route TLS note).

## Roadmap

- **Phase 1 — Foundation:** monorepo, Ktor server in a
  foreground service, status + device-info endpoints, Room skeleton,
  Overview dashboard served from the app, debug APK.
- **Phase 2 — Security & Settings:** token auth + QR
  pairing, per-client sessions (30 days, revocable), rate limiting,
  audit logging, sessions UI on the phone and the dashboard. Also the
  two Phase 1 verification fixes (battery label, address selection).
- **Phase 3 — Gallery + File Manager:** photo/video browsing from
  MediaStore (thumbnails, viewer, filters, download, honest delete),
  SAF file manager (granted folders, browse, preview, upload,
  mkdir/rename/delete), view tokens for browser-native media elements,
  HTTP Range streaming, Room v3 (`file_roots`).
- **Phase 4 — Smart Search:** on-device semantic photo
  search. MobileCLIP-S0 (ONNX, downloaded once with SHA-256
  verification) runs on the phone and indexes photos into embeddings
  stored in Room (`media_embeddings`), alongside MediaStore date/time
  metadata. The dashboard Search page takes a natural-language
  description plus an optional date range and returns the closest
  matching photos to view or download. Everything stays on-device.
- **Phase 5 — Password + TOTP login (this release):** remote login
  for the public route — password (PBKDF2) + authenticator 2FA with
  backup codes, a rate-limited login endpoint, security headers, and
  sessions with origin info. The public relay/tunnel is a separate
  workstream, not this phase. (Release numbering has diverged from
  the original module-phase numbering: the modules below are the
  next releases, in their original order.)
- **Next — Notifications & WhatsApp inbox:** notification history and
  a WhatsApp notification inbox (notification events only — no chat
  history, no decryption).
- **Next — Contacts, Calls & SMS:** contacts browsing, call history,
  SMS inbox/send (subject to Android/Play restrictions).
- **Next — Device Control & Screen Sharing:** consent-based screen
  sharing, device controls.
