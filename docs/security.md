# PHANTOM — Security Model

> My phone. My data. My private ecosystem.

## Principles

1. **No cloud backend stores personal data.** The phone is the only
   server. Nothing is uploaded anywhere.
2. **Private network only — until Phase 5.** Phases 1–4 reached the
   dashboard and API over the owner's Tailscale tailnet only. Phase 5
   adds password + TOTP login for a public route (see "Phase 5" below):
   the login page is then reachable from any browser through a relay
   (a separate workstream), but the phone itself never listens on a
   public socket — the relay bridges to the phone over the tailnet.
   The phone-side controls (password, 2FA, lockouts, headers) are
   built for that exposure regardless of which relay serves the page.
3. **Least privilege, per phase.** Each module requests only the Android
   permissions it needs, at the point of use. Phase 1 requests no media,
   contacts, SMS, call-log or notification permissions at all. Phase 3
   adds photo access (READ_MEDIA_IMAGES / READ_MEDIA_VIDEO) and
   user-granted SAF folders — both requested in the app with a plain
   explanation, never silently.
4. **Audit everything security-relevant.** Server starts/stops are logged
   to the append-only `audit_logs` table from Phase 1; logins, pairing,
   permission grants and destructive actions join it in later phases.
5. **No fake security.** A control that is not implemented is documented
   as missing — never implied to exist.

## Phase 1 threat model (superseded by Phase 2)

Phase 1 relied on Tailscale private-network isolation alone: anyone on
the owner's tailnet could call the API, and the server bound all
interfaces (same-Wi-Fi LAN could also reach it). That was acceptable in
Phase 1 because the only exposed data was device metadata. **Phase 2
closes it:** every API endpoint now requires a Bearer session token
(see above), so tailnet membership alone no longer grants access. The
remaining known limitations are the plain-HTTP same-Wi-Fi fallback
(see the HTTPS decision above) and the absence of an audit-log viewer
UI (the log exists in Room; viewing it from the UI is a later phase).

## Phase 2 (implemented): authentication & pairing

- **Bearer token auth on every API route.** A random 32-byte token
  (`ph_` + base64url) is generated at runtime per pairing — never
  hardcoded, never in source. Only its SHA-256 hash is stored (Room
  `sessions` table, kind = `client`); the raw token is shown to the
  browser once, when pairing completes. Missing/invalid/revoked/expired
  tokens get 401, including for unknown `/api/*` paths (route existence
  is not leaked).
- **QR-code pairing with on-phone approval.** The phone app generates a
  one-time 6-digit code (single-use, 5-minute expiry) and shows it as a
  QR code (dashboard URL + code) and as readable digits. The browser
  submits the code; the pairing only completes when the phone owner
  taps **Approve** in the app. The code alone never yields a token —
  the approval tap is the real security.
- **Sessions:** 30-day expiry, stored in Room, listed in the phone app
  and on the dashboard. **Revoke all sessions** (phone app and
  dashboard) invalidates every token immediately — the emergency
  control if a laptop is lost or untrusted. Per-browser logout revokes
  just that session.
- **Rate limiting:** 5 failed pairing attempts from one client → a
  15-minute lockout (429). A 6-digit code is guessable in principle;
  the lockout plus the 5-minute expiry plus the mandatory phone
  approval make blind guessing impractical.
- **Audit logging:** pairing requested/approved/denied/expired/cancelled,
  pairing failures, session revoked, revoke-all, and rate-limit
  lockouts are appended to `audit_logs`. Audit details never contain
  codes or tokens (pairing ids are truncated to 8 chars). Failed token
  validations are deliberately NOT audit-logged: a dead token makes
  the dashboard poll with 401s every 10 s, which would flood the log.
- **Token storage:** the browser keeps its token in localStorage. That
  is readable by any script running on the same origin — acceptable
  here because the origin serves only PHANTOM's own bundle (no
  third-party scripts, no CDN resources). A token stolen from the
  browser is still bounded: 30-day expiry, revocable from the phone.

## HTTPS decision (Phase 2, honest)

**PHANTOM does not use HTTPS in Phase 2. This is a deliberate,
documented decision, not an oversight:**

- On the normal path — laptop to phone over Tailscale — every byte is
  already encrypted by Tailscale's WireGuard tunnel. Adding TLS on top
  would encrypt twice and buy nothing against a network attacker.
- A self-signed certificate would force the browser to click through a
  trust warning on every new browser, train the user to ignore
  certificate warnings, and still prove nothing (anyone can mint a
  self-signed cert for any name). That is worse than honest plain HTTP
  on a private tunnel.
- **The real gap is the same-Wi-Fi fallback:** on that path the traffic
  (including the Bearer token) is visible to anyone else on the LAN.
  That is documented here and in the app (the fallback address is
  labelled as same-Wi-Fi). Mitigations in place: tokens are random
  32-byte values, sessions expire in 30 days, and any session can be
  revoked from the phone in seconds. The fallback exists so the
  dashboard still works when Tailscale is down; users who do not trust
  their LAN should use the Tailscale address only.
- **Future option (not implemented):** Tailscale can issue a real
  Let's Encrypt certificate for the phone's MagicDNS name
  (`tailscale cert`), which would give valid HTTPS on the tailnet
  without trust warnings. That needs the certificate provisioned onto
  the phone (the Tailscale CLI is not available on Android), so it is
  a later phase, not Phase 2. No TLS is claimed until it ships.
- **Phase 5 note:** on the public route, TLS terminates at the relay
  edge (separate workstream) and the relay-to-phone leg runs over
  the tailnet, so a login password is never sent in the clear over
  the public internet — but the relay itself sees the plaintext
  (see the Phase 5 section above). The phone server still serves
  plain HTTP locally; that is unchanged.

## Phase 3 (implemented): Gallery + File Manager

- **Photo access (MediaStore).** The Gallery reads only what
  MediaStore exposes under the granted photo permission. On Android
  14+, if the user grants **limited** photo access, only the selected
  photos are visible — the server reports `limitedAccess: true` and
  the dashboard says so, rather than pretending the library is whole.
  Without any photo permission, Gallery endpoints return 403
  `permission_required` (no data leaks through an empty list). The
  permission is requested from the phone app with an explanation; the
  dashboard never triggers a permission prompt remotely.
- **Media delete is honest, not forced.** On Android 11+, deleting
  media another app created raises `RecoverableSecurityException` —
  Android wants a system confirmation dialog the server cannot show.
  The API returns `deleted: false, needsConfirmation: true` and the
  dashboard tells the user to delete on the phone. PHANTOM never
  claims a delete succeeded when it did not, and never attempts to
  bypass the confirmation.
- **File access is scoped to granted folders (SAF).** The File Manager
  can only touch folders the user picked in the system folder picker
  on the phone. Each grant is a persisted URI permission plus a Room
  row (`file_roots`); grants are listed in the app and revocable
  there. The raw SAF URI is never exposed by the API — roots are
  addressed by numeric id. Every path is validated server-side
  (`..`, `.`, empty segments, leading `/`, backslashes, NUL all
  rejected) and resolved by walking document children by name, so no
  request can escape its granted root. Revoked or deleted folders
  return 404, not a partial listing.
- **Destructive actions need two confirmations.** The dashboard asks
  the user to confirm rename/delete; the server then requires its own
  confirmation flag (`confirm: true` in the rename body,
  `?confirm=true` on delete) and refuses without it. Folder delete is
  recursive (children first) — the dialog says so. Media/file deletes
  and renames are audit-logged.
- **View tokens.** `<img>`, `<video>`, `<iframe>` and anchor downloads
  cannot send an Authorization header, so media and file bytes can be
  fetched with a view token instead: 10-minute expiry, bound to
  exactly one resource, hash stored in memory only (a server restart
  invalidates outstanding tokens). The 30-day session token never
  appears in a URL, so it cannot leak through browser history or
  referrer headers. A view token is accepted only on the
  thumb/stream/download paths — never as a general API credential.

## Phase 4 (implemented): Smart Search

- **Model download is verified, not trusted.** The model files come
  from Hugging Face (`Xenova/mobileclip_s0`, a public Transformers.js
  export) over HTTPS, downloaded to a `.tmp` file first and only
  renamed into place after both the byte size and the SHA-256
  checksum match the pinned values in `SearchModel`. A failed or
  corrupt download is reported honestly with a retry — a bad file
  can never look ready. The files live in the app's private files
  directory (`filesDir/search/`), not in shared storage.
- **Embeddings never leave the phone.** The embedding index is Room
  rows in the app's private database. Search queries are embedded on
  the phone and compared locally; neither the query text nor any
  photo is sent to any cloud service — the only network the model
  download ever touches is the one-time Hugging Face fetch.
- **Search endpoints are authenticated like everything else.** Both
  `/api/v1/media/search` and `/api/v1/search/status` require a Bearer
  session token; unauthenticated requests get 401. Search results
  respect the photo permission: without photo access the endpoint
  returns 403 `permission_required`, and with limited (Android 14+)
  access only the selected photos are indexed and searchable.
- **No remote triggering.** The model download and the index build
  can only be started from the phone app — there is no API to trigger
  them from the dashboard, so a paired browser cannot make the phone
  download 65 MB or start a battery-heavy indexing job.
- **Embeddings are keyed by model version.** Rows carry the model
  version that produced them; a version bump drops stale embeddings
  (vectors from a different model are meaningless in the new model's
  space), so a model change can never silently mix vector spaces.
- **Embeddings are metadata, not photos.** A 512-float vector cannot
  be inverted into the original photo in any practical sense — but it
  is still derived from personal photos, so it is stored with the same
  care as other metadata: private app storage, never exported, never
  uploaded.

## Phase 5 (implemented): password + TOTP login for the public route

Phase 5 assumes the login page is reachable from the public internet
through a relay (separate workstream). The threat model changes from
"anyone on my tailnet" to "anyone on the internet can knock on the
login page". The controls below are the phone-side answer to that;
they do not depend on the relay for their strength.

- **Password: PBKDF2-HMAC-SHA256, 210,000 iterations** (OWASP 2023),
  fresh 32-byte random salt per password, stored as
  `pbkdf2-sha256$<iterations>$<base64 salt>$<base64 hash>`. The
  plaintext is never stored, never logged, and never leaves the
  browser except over the encrypted path to the phone. Minimum 12
  characters enforced; character-class checks are guidance only, so
  a long passphrase of plain words is accepted. Changing the
  password requires the current password and revokes all sessions.
  The password is set by the owner in the phone app — PHANTOM never
  invents one, and remote login refuses to work until one exists
  (403 `password_not_set`).
- **TOTP 2FA (RFC 6238):** a per-install 160-bit secret generated
  with `SecureRandom`, enrolled by scanning a QR code (`otpauth://`
  URI) or typing the manual Base32 code into any authenticator app.
  The secret is encrypted at rest with **AES-256-GCM under an
  Android Keystore key** (`phantom_totp_key`); only the ciphertext
  is stored in Room. The Keystore key deliberately has **no
  user-authentication requirement**: the server must verify TOTP
  codes while the phone is locked and unattended — that is the
  whole point of remote login. The trade-off is documented: a
  rooted device or a full app-data extraction could in principle
  recover the secret, but the Keystore still keeps it out of a
  plain database copy. Login accepts the current code ±1 step
  (30 s) to tolerate clock drift.
- **Backup codes:** 10 single-use codes (50 bits each), shown once
  at enrollment and stored as SHA-256 hashes. A used code is
  consumed atomically (a concurrent second use cannot both succeed).
  Regeneration needs the password and invalidates the old set.
  A session created with a backup code is marked as such
  (`createdVia: "backup_code"`) so the owner can see it in the
  Sessions card — a backup-code login the owner did not make is a
  signal to reset 2FA.
- **2FA reset is phone-only.** There is no API to disable 2FA from
  the browser; reset happens in the phone app, with the password,
  and revokes all sessions. A stolen password alone can never turn
  the second factor off remotely.
- **No enumeration.** A wrong password and a wrong code produce the
  exact same response: 401 `invalid_login` with the same message.
  There is no username, so there is nothing to enumerate — and the
  login page never says whether an account exists. The only
  setup-state leak is `GET /api/v1/auth/login/status`, which
  reports whether a password/2FA is configured (the login page
  needs it to show the right fields); it reveals no credential.
- **Rate limiting: per-IP AND per-account**, 5 failures → 15-minute
  lockout (429 with `Retry-After`). The per-account lockout is a
  deliberate trade-off: an attacker who knows the login URL can
  trigger a 15-minute lockout for the owner, but cannot get in —
  and pairing (which needs the phone in hand and its own separate
  lockout) stays available as the owner's way in. Login failures
  and pairing failures use separate counters, so an attack on one
  does not lock the other.
- **Audit logging:** every login attempt is appended to
  `audit_logs` with success/failure, IP, and timestamp — never
  with a password or code. Last-login time + IP are also kept on
  the credentials row for the phone app's Security card.
- **Security headers on every response**, including early 401s:
  `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`,
  `Referrer-Policy: no-referrer`, and a Content-Security-Policy
  scoped to the SPA (`default-src 'self'`, no third-party origins).
  The dashboard loads no external resources, so the CSP is tight
  by construction.
- **Sessions reuse the Phase 2 scheme:** same `ph_` tokens,
  hash-only storage, 30-day expiry, list/revoke-all/Sign out. The
  only additions are the origin columns (`createdFromIp`,
  `createdVia`) so the owner can see how each session got in.

**What Phase 5 does NOT do (honest gaps):**

- The phone server itself still serves plain HTTP. On the public
  route, TLS is terminated at the relay edge and the relay-to-phone
  leg runs over the tailnet (WireGuard-encrypted) — so the path is
  two encrypted legs with the relay in the middle. **This is not
  end-to-end zero-trust**: the relay sees the plaintext of the
  login page traffic. The relay is a separate workstream; its
  security properties are documented there, not claimed here.
- There is no device attestation or trusted-device list yet: any
  browser with the password + code gets in. The Sessions card and
  revoke-all are the compensating controls.
- No audit-log viewer UI yet (events are recorded in Room; viewing
  is a later phase) — so login attempts are logged but not yet
  visible without a database read.

## Later phases

- **WhatsApp inbox:** notification events only — no chat history, no
  decryption, no message sending.
- **Calls/SMS:** subject to Android and Play Store restrictions; SMS send
  requires explicit per-message confirmation in a later phase (never
  bulk/automated).
- **Screen sharing:** consent-based, with a visible on-phone indicator
  while sharing is active.

## Data handling

- Room (`phantom.db`) stores metadata and audit records only — never
  copies of media or message content.
- The database lives in the app's private storage; Android backup is
  enabled for the app, so it follows the device's normal backup policy.
  (A later phase may exclude the database from backups.)
- No analytics, no crash reporting, no third-party SDKs phone home.
  The React dashboard loads no external resources (system fonts only).
