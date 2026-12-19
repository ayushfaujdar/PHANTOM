# PHANTOM — API Reference (v1)

Base URL: `http://<phone-tailscale-ip>:8081`

All endpoints are served by the phone itself. Responses are JSON
(`Content-Type: application/json`).

## Authentication (Phase 2, extended in Phase 5)

Every API endpoint requires a Bearer session token, **except** the
public bootstrap endpoints: the two pairing endpoints, the login
endpoint, and the login-status endpoint below. Send the token as:

```
Authorization: Bearer ph_<43 base64url characters>
```

- Missing, unknown, revoked or expired token → **401**
  `{"error": "unauthorized", ...}`. This applies to unknown `/api/*`
  paths too (route existence is not leaked); an authenticated request
  to an unknown path gets the JSON 404 instead.
- Sessions last **30 days**. The dashboard stores its token in the
  browser (localStorage) and logs in or re-pairs when it expires.
- Only the token's SHA-256 hash is stored on the phone (Room); the raw
  token is shown to the browser once, when pairing completes or a
  login succeeds.

**Login flow (Phase 5, remote).** The owner sets a password in the
phone app (and optionally enrolls a TOTP second factor), then any
browser logs in with `POST /api/v1/auth/login` — no phone approval
is needed. A wrong password and a wrong code both return the same
401 `invalid_login` (no enumeration). If no password is set, login
returns 403 `password_not_set` and the dashboard points at the
phone app. Failed logins are rate-limited per-IP and per-account:
5 failures → 15-minute lockout (429 `rate_limited`, with a
`Retry-After` header). `GET /api/v1/auth/login/status` tells the
login page whether a password and 2FA are set up, so it shows the
right fields.

**View tokens (Phase 3).** `<img>`, `<video>`, `<iframe>` and anchor
downloads cannot send an Authorization header, so media and file bytes
can also be fetched with a short-lived **view token**: `POST
/api/v1/media/{id}/view-token` or `POST /api/v1/files/view-token` (both
authenticated) return a `vt_…` token valid for **10 minutes for exactly
one resource**; pass it as `?t=…` on the thumb/stream/download path.
The 30-day session token never appears in a URL. Only the token's
SHA-256 hash is kept (in memory only — a server restart invalidates
outstanding view tokens). A view token for the wrong resource, an
unknown token, or an expired token gets 401.

**Pairing flow** (how a browser gets a token):

1. Phone app → **Pair new device**: shows a QR code (dashboard URL +
   code) and a 6-digit code. The code is single-use and expires in
   5 minutes.
2. Browser → `POST /auth/pair/request` with the code. A valid code is
   consumed and becomes a pairing request awaiting approval.
3. Phone owner taps **Approve** (or Deny) in the app.
4. Browser polls `GET /auth/pair/status` until the state is `approved`
   and picks up the session token.

Failed pairing attempts are rate-limited: 5 failures from one client
→ 15-minute lockout (429 `rate_limited`).

The wire contract (TypeScript types + JSON Schema) lives in
`shared/api-contracts/` and is the single source of truth — the Kotlin
models in `android-host/.../server/ApiModels.kt` mirror it.

## POST /api/v1/auth/pair/request

Submit a pairing code. Public (no token yet).

**Request body**

```json
{
  "code": "123456",
  "clientLabel": "Chrome · Windows"
}
```

| Field | Meaning |
| --- | --- |
| `code` | The 6-digit pairing code shown by the phone app |
| `clientLabel` | Optional human-readable client description (max 100 chars) |

**Response 200** — code accepted, awaiting approval on the phone:

```json
{
  "pairingId": "9f2c…",
  "status": "pending_approval",
  "expiresAt": 1763832000000
}
```

**Response 401** `pairing_rejected` — code invalid or expired.
**Response 429** `rate_limited` — too many failed attempts; try later.
**Response 400** `bad_request` — body is not `{ code, clientLabel? }`.

## GET /api/v1/auth/pair/status?pairingId=…

Poll a pairing request's outcome. Public (no token yet).

**Response 200**

```json
{
  "pairingId": "9f2c…",
  "status": "approved",
  "token": "ph_…",
  "expiresAt": 1763832000000
}
```

| `status` | Meaning |
| --- | --- |
| `pending_approval` | Waiting for the phone owner; `token` is null |
| `approved` | Approved; `token` holds the session token |
| `denied` | Denied on the phone; `token` is null |
| `expired` | Approval window elapsed; `token` is null |

**Response 404** `not_found` — unknown pairing id (or already pruned).
**Response 400** `bad_request` — `pairingId` query parameter missing.

## POST /api/v1/auth/login

Log in with the password (and a TOTP or backup code when 2FA is on).
Public (no token yet). Returns a session token on success — the same
`ph_` scheme, hash-only storage, 30-day expiry as pairing.

**Request body**

```json
{
  "password": "correct horse battery staple",
  "totp": "123456",
  "clientLabel": "Chrome · Windows"
}
```

| Field | Meaning |
| --- | --- |
| `password` | The login password set in the phone app |
| `totp` | Optional. The 6-digit authenticator code — or a single-use backup code — required when 2FA is enabled, ignored otherwise |
| `clientLabel` | Optional human-readable client description (max 100 chars) |

**Response 200**

```json
{
  "token": "ph_…",
  "expiresAt": 1766424000000,
  "backupCodesRemaining": 9,
  "usedBackupCode": false
}
```

`backupCodesRemaining` is the unused backup-code count, or `null`
when 2FA is off. `usedBackupCode` is true when a backup code (not
the authenticator) was used — the dashboard Sessions card flags
such sessions.

**Response 401** `invalid_login` — wrong password or wrong code.
Deliberately the same error for both (no enumeration).
**Response 403** `password_not_set` — no login password exists yet;
set one in the PHANTOM app on the phone.
**Response 429** `rate_limited` — too many failed attempts; the
`Retry-After` header says how many seconds to wait.
**Response 400** `bad_request` — body is not
`{ password, totp?, clientLabel? }`.

## GET /api/v1/auth/login/status

Whether remote login is set up — the login page uses this to show
the password form only when a password exists, and the
authenticator field only when 2FA is on. Public (no token yet).
It reveals setup state, not credentials.

**Response 200**

```json
{ "passwordSet": true, "totpEnabled": true }
```

## POST /api/v1/auth/logout

Revokes the calling session. Authenticated.

**Response 200**

```json
{ "ok": true }
```

## GET /api/v1/auth/sessions

Lists the phone's active paired sessions. Authenticated.

**Response 200**

```json
{
  "sessions": [
    {
      "id": 7,
      "clientLabel": "Chrome · Windows",
      "createdAt": 1763832000000,
      "expiresAt": 1766424000000,
      "lastSeenAt": 1763835600000,
      "isCurrent": true,
      "createdFromIp": "203.0.113.7",
      "createdVia": "login"
    }
  ]
}
```

The token itself is never exposed here. `isCurrent` marks the session
making this request. `createdFromIp` is the remote host that created
the session (Phase 5; `null` for pre-Phase 5 rows, and behind the
public relay it is the relay's address unless the relay forwards the
real client IP). `createdVia` is `pairing` (phone-approved pairing),
`login` (password + 2FA) or `backup_code` (password + a single-use
backup code); `null` for pre-Phase 5 rows, which read as pairing
sessions.

## POST /api/v1/auth/revoke-all

Revokes every paired session, including the caller's. Authenticated.
(Emergency control — also available in the phone app.)

**Response 200**

```json
{ "revokedCount": 2 }
```

## GET /api/v1/status

Is the server up, and since when. Authenticated.

**Response 200**

```json
{
  "status": "ok",
  "app": "PHANTOM",
  "version": "0.3.0",
  "serverStartedAt": 1763832000000,
  "serverUptimeMillis": 123456,
  "deviceUptimeMillis": 987654321
}
```

| Field | Meaning |
| --- | --- |
| `status` | Always `"ok"` when this response is served |
| `app` | Application name |
| `version` | Application version |
| `serverStartedAt` | Epoch millis the embedded server started |
| `serverUptimeMillis` | Milliseconds since the embedded server started |
| `deviceUptimeMillis` | Milliseconds since the device booted (`SystemClock.elapsedRealtime`) |

## GET /api/v1/device/info

Live device facts, read from Android APIs at request time. Authenticated. Nothing is
cached and nothing is hardcoded: if Android cannot report a value, the
response says so (`percent: -1`, `externalStorage: null`) instead of
inventing a number.

**Response 200**

```json
{
  "model": "moto g96 5G",
  "manufacturer": "motorola",
  "device": "lake",
  "androidVersion": "16",
  "sdkInt": 36,
  "battery": {
    "percent": 73,
    "charging": true,
    "chargingSource": "ac"
  },
  "internalStorage": {
    "totalBytes": 128000000000,
    "availableBytes": 54000000000,
    "label": "Internal storage"
  },
  "externalStorage": {
    "totalBytes": 128000000000,
    "availableBytes": 54000000000,
    "label": "Shared storage"
  }
}
```

| Field | Source |
| --- | --- |
| `model` / `manufacturer` / `device` | `Build.MODEL` / `Build.MANUFACTURER` / `Build.DEVICE` |
| `androidVersion` / `sdkInt` | `Build.VERSION.RELEASE` / `Build.VERSION.SDK_INT` |
| `battery.percent` | Sticky `ACTION_BATTERY_CHANGED` broadcast (`EXTRA_LEVEL` / `EXTRA_SCALE`); `-1` when unreported |
| `battery.charging` | `EXTRA_STATUS` is `CHARGING` or `FULL` |
| `battery.chargingSource` | `EXTRA_PLUGGED`: `ac`, `usb`, `wireless`, `none`, `unknown` |
| `internalStorage` | `StatFs` on the data directory |
| `externalStorage` | `StorageStatsManager` totals for the primary volume; `null` when Android cannot report them |

## Gallery — MediaStore (Phase 3)

All Gallery endpoints are authenticated (Bearer session token, or a
view token where noted). Media is read from `MediaStore` — the phone's
own photo/video index. The app needs the photo permission
(`READ_MEDIA_IMAGES` / `READ_MEDIA_VIDEO`); without it, list
endpoints return **403** `permission_required` and the dashboard
explains how to grant it. On Android 14+, if the user granted
**limited** photo access, only the selected photos are visible and
every list response carries `"limitedAccess": true`.

Dates: the item's effective date is `dateTaken` when MediaStore has
one, otherwise `dateAdded` — the `from`/`to` filters and the
`newest`/`oldest` sorts use that same effective date.

### GET /api/v1/media

Paginated list, newest first by default. Authenticated.

| Query param | Meaning |
| --- | --- |
| `limit` | Page size, default 50, max 100 |
| `offset` | Items to skip, default 0 |
| `type` | `image`, `video`, or `all` (default) |
| `bucket` | Album name (exact match), e.g. `Camera` |
| `from` / `to` | Effective-date range, epoch millis (inclusive) |
| `q` | Case-insensitive substring match on the file name |
| `sort` | `newest` (default), `oldest`, or `largest` |

**Response 200**

```json
{
  "items": [
    {
      "id": 12345,
      "name": "IMG_20261122_183001.jpg",
      "mimeType": "image/jpeg",
      "type": "image",
      "dateTaken": 1763826601000,
      "dateAdded": 1763826601000,
      "size": 2841024,
      "width": 4032,
      "height": 3024,
      "durationMs": null,
      "bucket": "Camera",
      "path": "DCIM/Camera/IMG_20261122_183001.jpg"
    }
  ],
  "total": 1876,
  "hasMore": true,
  "limitedAccess": false
}
```

`durationMs` is set only for videos. `width`/`height` are `null`
when MediaStore does not know them.

**Response 403** `permission_required` — photo access not granted.
**Response 400** `bad_request` — bad `type`, `sort`, or numeric param.

### GET /api/v1/media/buckets

Album names with item counts (for the Gallery filter). Authenticated.

**Response 200**

```json
{ "buckets": [{ "name": "Camera", "count": 1175 }, { "name": "Screenshots", "count": 104 }] }
```

### GET /api/v1/media/{id}

One item's metadata (same shape as an entry in the list). Authenticated.

**Response 404** `not_found` — unknown media id.

### GET /api/v1/media/{id}/thumb

A ~512px JPEG thumbnail (`Content-Type: image/jpeg`), generated with
`ContentResolver.loadThumbnail`. Authenticated — Bearer token, or a
view token for this item as `?t=…`.

**Response 404** `not_found` — unknown media id.

### GET /api/v1/media/{id}/stream

The full file bytes, with the file's real content type. Supports
**HTTP Range** (`Range: bytes=start-end`, `start-`, `-suffix`) with
206 Partial Content, so video players can seek. Authenticated —
Bearer token, or a view token for this item as `?t=…`.

| Query param | Meaning |
| --- | --- |
| `download=1` | Serve as `Content-Disposition: attachment` (download) instead of `inline` |

**Response 404** `not_found` — unknown media id.
**Response 416** — unsatisfiable range (with `Content-Range: bytes */<size>`).

### POST /api/v1/media/{id}/view-token

Mints a 10-minute view token for one media item (for `<img>`/`<video>`
and anchor downloads). Authenticated (Bearer).

**Response 200**

```json
{ "token": "vt_…", "expiresAt": 1763832600000, "resource": "media:12345" }
```

### DELETE /api/v1/media/{id}

Deletes one photo/video. Authenticated. The response is always
honest about the outcome:

**Response 200** — deleted:

```json
{ "deleted": true, "needsConfirmation": false, "message": null }
```

**Response 200** — Android refused without an on-phone confirmation
(`RecoverableSecurityException`, Android 11+ for media another app
created). The server cannot show that system dialog, so the file
stays and the dashboard tells the user to delete it on the phone:

```json
{
  "deleted": false,
  "needsConfirmation": true,
  "message": "Android needs a confirmation on the phone to delete this file. Delete it from the phone's Photos app instead."
}
```

**Response 404** `not_found` — unknown media id.

## Smart Search — on-device semantic photo search (Phase 4)

Describe a photo in words and the phone finds it. The query text is
embedded on the phone itself (MobileCLIP-S0 via ONNX Runtime) and
compared against the stored embedding index — nothing is sent to any
cloud service. See [architecture.md](architecture.md) for the model
choice, the indexing design, and why it is lightweight.

Search only covers photos that have been indexed (the index is built
from the phone app's Smart Search card). The model download and the
index build are phone-side actions — there is no API to trigger them
remotely, by design.

### GET /api/v1/media/search

Ranked matches for a description, best first. Authenticated.

| Query param | Meaning |
| --- | --- |
| `q` | **Required.** Description of the photo, e.g. `birthday cake with candles` |
| `from` / `to` | Effective-date range, epoch millis (inclusive) — the same effective date as the Gallery (`dateTaken` ?: `dateAdded`) |
| `type` | `image`, `video`, or `all` (default) |
| `limit` | Max results, default 20, max 50 |

**Response 200**

```json
{
  "results": [
    {
      "item": {
        "id": 12345,
        "name": "IMG_20261122_183001.jpg",
        "mimeType": "image/jpeg",
        "type": "image",
        "dateTaken": 1763826601000,
        "dateAdded": 1763826601000,
        "size": 2841024,
        "width": 4032,
        "height": 3024,
        "durationMs": null,
        "bucket": "Camera",
        "path": "DCIM/Camera/IMG_20261122_183001.jpg"
      },
      "score": 0.31
    }
  ],
  "indexedCount": 1876,
  "totalCount": 2111,
  "indexEmpty": false
}
```

`score` is the cosine similarity between the query and the photo
(0..1; for this small model, correct matches typically score
~0.2–0.3 and unrelated photos ~0.05–0.15 — the dashboard shows the
score so the user can judge). `indexedCount`/`totalCount` let the
dashboard show index coverage.

**Response 200, empty index** — the model is ready but no photos have
been indexed yet. The dashboard prompts the user to build the index
from the phone app:

```json
{ "results": [], "indexedCount": 0, "totalCount": 2111, "indexEmpty": true }
```

**Response 409** `model_not_ready` — the search model is not
downloaded (or failed to load). Download it from the phone app.
**Response 403** `permission_required` — photo access not granted.
**Response 400** `bad_request` — missing/blank `q`, or a bad `type`.

### GET /api/v1/search/status

Model + index readiness for the dashboard status bar. Authenticated.
Polled every 5 s while the Search page is open.

**Response 200**

```json
{
  "modelState": "ready",
  "modelDownloadProgress": null,
  "indexedCount": 1876,
  "totalCount": 2111,
  "indexingState": "completed",
  "indexingSkipped": 2,
  "modelVersion": "mobileclip-s0-fp16-int8-v1",
  "error": null
}
```

`modelState` is `not_downloaded` | `downloading` | `ready` | `error`
(`modelDownloadProgress` is 0..1 while downloading, else `null`).
`indexingState` is `idle` | `indexing` | `completed` | `cancelled` |
`failed`. `indexingSkipped` counts photos whose thumbnails could not
be read in the last completed run. `error` carries the human-readable
detail when either state is an error.

## File Manager — Storage Access Framework (Phase 3)

All File Manager endpoints are authenticated (Bearer session token,
or a view token where noted). Files are accessed only inside folders
the user granted on the phone via the system folder picker; each
granted folder is a **root** (persisted URI permission + a Room row).
There is no access to any folder the user did not grant.

Paths are relative to a root (`""` is the root itself), joined with
`/`. Every path is validated server-side: `..`, `.`, empty segments,
leading `/`, backslashes and NUL bytes are rejected with **400**
`bad_request` — no path can escape its root. The raw SAF URI of a
root is never exposed by the API.

### GET /api/v1/files/roots

The granted folders. Authenticated.

**Response 200**

```json
{
  "roots": [
    { "id": 1, "displayName": "Downloads", "grantedAt": 1763832000000 }
  ]
}
```

### GET /api/v1/files?root=…&path=…

Lists one folder (directories first, then files, each group sorted
by name). Authenticated.

| Query param | Meaning |
| --- | --- |
| `root` | Root id (required) |
| `path` | Folder path relative to the root, `""` for the root itself |

**Response 200**

```json
{
  "root": { "id": 1, "displayName": "Downloads", "grantedAt": 1763832000000 },
  "path": "sub",
  "items": [
    { "name": "inner.txt", "type": "file", "size": 11, "modified": 1763826601000, "mimeType": "text/plain" },
    { "name": "photos", "type": "dir", "size": 0, "modified": 1763826601000, "mimeType": null }
  ]
}
```

**Response 400** `bad_request` — bad root id, bad path, or the path
is a file, not a folder.
**Response 404** `not_found` — unknown root or unknown path.

### GET /api/v1/files/download?root=…&path=…

Streams one file's bytes, with its real content type. Supports
**HTTP Range** (206 Partial Content). Authenticated — Bearer token,
or a view token for this file as `?t=…`.

| Query param | Meaning |
| --- | --- |
| `root` / `path` | The file (required) |
| `inline=1` | Serve as `Content-Disposition: inline` so the browser previews PDFs and images instead of downloading |

**Response 400** `bad_request` — bad path.
**Response 404** `not_found` — unknown root/path, or the path is a folder.
**Response 416** — unsatisfiable range.

### POST /api/v1/files/view-token

Mints a 10-minute view token for one file (for `<iframe>` previews
and anchor downloads). Authenticated (Bearer).

**Request body**

```json
{ "root": 1, "path": "sub/report.pdf" }
```

**Response 200**

```json
{ "token": "vt_…", "expiresAt": 1763832600000, "resource": "file:1:sub/report.pdf" }
```

### POST /api/v1/files/upload?root=…&path=…

Multipart upload into a folder. Authenticated. Send one or more
`file` parts; the file name comes from each part's filename.

| Query param | Meaning |
| --- | --- |
| `root` / `path` | Destination folder (required root) |
| `overwrite=true` | Replace same-named files (default: conflict) |

**Response 200**

```json
{ "uploaded": [{ "name": "notes.txt", "size": 1234 }] }
```

**Response 400** `bad_request` — bad path, or no `file` parts.
**Response 409** `already_exists` — a same-named file exists and
`overwrite` was not set (the existing file is untouched).
**Response 404** `not_found` — unknown root or destination folder.

### POST /api/v1/files/mkdir

Creates a subfolder. Authenticated.

**Request body**

```json
{ "root": 1, "path": "", "name": "new-folder" }
```

**Response 200** `{ "ok": true }`.
**Response 400** `bad_request` — bad path or bad name.
**Response 409** `already_exists` — a file or folder with that name
already exists.
**Response 404** `not_found` — unknown root or parent folder.

### POST /api/v1/files/rename

Renames a file or folder. Authenticated. The body must carry
`"confirm": true` — the dashboard asks the user to confirm first,
and the server refuses without it.

**Request body**

```json
{ "root": 1, "path": "old.txt", "newName": "new.txt", "confirm": true }
```

**Response 200** `{ "ok": true }`.
**Response 400** `bad_request` — bad path/name, or `confirm` missing/false
(`confirmation_required`).
**Response 409** `already_exists` — the new name is already taken.
**Response 404** `not_found` — unknown root or path.

### DELETE /api/v1/files?root=…&path=…&confirm=true

Deletes a file or folder (folders are deleted recursively, children
first). Authenticated. `confirm=true` is required — without it the
server refuses with **400** `confirmation_required`.

**Response 200** `{ "ok": true }`.
**Response 400** `bad_request` — bad path or confirmation missing.
**Response 404** `not_found` — unknown root or path.

## Errors

Unknown `/api/*` paths return JSON 404 — but only to authenticated
requests; unauthenticated requests get 401 first (see Authentication).

```json
{
  "error": "not_found",
  "message": "No such API endpoint: /api/v1/nope"
}
```

| Status | `error` | Meaning |
| --- | --- | --- |
| 400 | `bad_request` | Malformed body or missing parameter |
| 400 | `confirmation_required` | Rename/delete attempted without the confirmation flag |
| 401 | `unauthorized` | Missing/invalid/expired/revoked session token |
| 401 | `pairing_rejected` | Pairing code invalid or expired |
| 401 | `invalid_login` | Login password or code wrong — deliberately the same error for both |
| 403 | `password_not_set` | Remote login attempted before any password was set in the phone app |
| 403 | `permission_required` | The phone app has not been granted the Android permission the endpoint needs (e.g. photo access) |
| 404 | `not_found` | Unknown API endpoint, pairing id, media id, file root or path |
| 409 | `already_exists` | Upload/mkdir/rename target name already exists |
| 409 | `model_not_ready` | Smart Search model is not downloaded (or failed to load) |
| 416 | `bad_request` | Requested HTTP range is not satisfiable |
| 429 | `rate_limited` | Too many failed pairing or login attempts |
| 500 | `internal_error` | Unexpected server failure |
| 500 | `search_failed` | Smart Search query embedding failed |

Every response — including 401s and errors — carries the security
headers: `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`,
`Referrer-Policy: no-referrer`, and a Content-Security-Policy scoped
to the SPA (`default-src 'self'`; no third-party origins).

Unknown non-API paths fall back to the dashboard's `index.html`
(SPA routing), so only `/api/*` paths ever see these JSON errors.
