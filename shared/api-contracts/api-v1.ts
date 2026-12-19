/**
 * PHANTOM API v1 — shared wire contract.
 *
 * Single source of truth for the JSON shapes the Android server sends and
 * the React dashboard reads. Keep in sync with
 * android-host/app/src/main/java/com/phantom/server/ApiModels.kt
 * and with api-v1.schema.json (JSON Schema for tooling).
 *
 * All endpoints are served by the phone itself over the private Tailscale
 * network, same origin as the dashboard (no CORS needed in production).
 */

export interface StatusResponse {
  /** Always "ok" when this response is served. */
  status: string;
  /** Application name, "PHANTOM". */
  app: string;
  /** Application version, e.g. "0.2.0". */
  version: string;
  /** Epoch millis when the embedded server started. */
  serverStartedAt: number;
  /** Milliseconds since the embedded server started. */
  serverUptimeMillis: number;
  /** Milliseconds since the device booted. */
  deviceUptimeMillis: number;
}

export interface BatteryInfo {
  /** Charge level 0–100, or -1 when Android cannot report it. */
  percent: number;
  /** True while charging or fully charged. */
  charging: boolean;
  /** "ac" | "usb" | "wireless" | "none" | "unknown". */
  chargingSource: string;
}

export interface StorageInfo {
  /** Total bytes on the volume. */
  totalBytes: number;
  /** Bytes available to the app on the volume. */
  availableBytes: number;
  /** Human-readable label, e.g. "Internal storage". */
  label: string;
}

export interface DeviceInfoResponse {
  /** e.g. "moto g96 5G" (Build.MODEL). */
  model: string;
  /** e.g. "motorola" (Build.MANUFACTURER). */
  manufacturer: string;
  /** Device codename (Build.DEVICE). */
  device: string;
  /** Android release, e.g. "16" (Build.VERSION.RELEASE). */
  androidVersion: string;
  /** SDK level, e.g. 36 (Build.VERSION.SDK_INT). */
  sdkInt: number;
  battery: BatteryInfo;
  /** App-data partition (StatFs on the data directory). */
  internalStorage: StorageInfo;
  /** Shared storage volume, or null when Android cannot report it. */
  externalStorage: StorageInfo | null;
}

export interface ErrorResponse {
  error: string;
  message: string;
}

/** POST /api/v1/auth/pair/request body. */
export interface PairRequest {
  /** The 6-digit pairing code shown by the phone app. */
  code: string;
  /** Human-readable client description, e.g. "Chrome · Windows". */
  clientLabel?: string;
}

/** POST /api/v1/auth/pair/request response: pairing awaits approval. */
export interface PairResponse {
  pairingId: string;
  /** Always "pending_approval" for this response. */
  status: string;
  /** Epoch millis the approval window closes. */
  expiresAt: number;
}

/** GET /api/v1/auth/pair/status response. */
export interface PairStatusResponse {
  pairingId: string;
  /** "pending_approval" | "approved" | "denied" | "expired". */
  status: string;
  /** Session token, present only while status is "approved". */
  token: string | null;
  /** Epoch millis the approval window closes. */
  expiresAt: number;
}

/** POST /api/v1/auth/login body (Phase 5, remote login). */
export interface LoginRequest {
  /** The login password set in the phone app. */
  password: string;
  /**
   * 6-digit authenticator code, or a single-use backup code — required
   * when 2FA is enabled, ignored otherwise.
   */
  totp?: string;
  /** Human-readable client description, e.g. "Chrome · Windows". */
  clientLabel?: string;
}

/** POST /api/v1/auth/login response: a session, like a pairing. */
export interface LoginResponse {
  /** Session token (store it; the browser sends it as a Bearer token). */
  token: string;
  /** Epoch millis the session expires (30 days after login). */
  expiresAt: number;
  /** Unused backup codes left, or null when 2FA is off. */
  backupCodesRemaining: number | null;
  /** True when a backup code (not the authenticator) was used. */
  usedBackupCode: boolean;
}

/** GET /api/v1/auth/login/status response: what the login page shows. */
export interface LoginStatusResponse {
  /** A login password has been set in the phone app. */
  passwordSet: boolean;
  /** A TOTP second factor is enabled. */
  totpEnabled: boolean;
}

/** One active client session (the token itself is never exposed). */
export interface SessionInfo {
  id: number;
  clientLabel: string;
  /** Epoch millis the session was created. */
  createdAt: number;
  /** Epoch millis the session expires (30 days after creation). */
  expiresAt: number;
  /** Epoch millis the session was last used. */
  lastSeenAt: number;
  /** True for the session making this request. */
  isCurrent: boolean;
  /**
   * Remote host that created the session (Phase 5), or null for
   * pre-Phase 5 rows. Behind the public relay this is the relay's
   * address unless the relay forwards the real client IP.
   */
  createdFromIp: string | null;
  /**
   * How the session was created (Phase 5): "pairing" (phone-approved
   * pairing), "login" (password + 2FA) or "backup_code" (password +
   * a single-use backup code). Null for pre-Phase 5 rows, which read
   * as pairing sessions.
   */
  createdVia: string | null;
}

/** GET /api/v1/auth/sessions response. */
export interface SessionsResponse {
  sessions: SessionInfo[];
}

/** POST /api/v1/auth/revoke-all response. */
export interface RevokeAllResponse {
  /** How many sessions were revoked (including the caller's). */
  revokedCount: number;
}

// ------------------------------------------------------------------
// Gallery (Phase 3): MediaStore photos and videos
// ------------------------------------------------------------------

/** One photo or video from MediaStore. */
export interface MediaItem {
  /** MediaStore row id. */
  id: number;
  /** File name, e.g. "IMG_20261122_123456.jpg". */
  name: string;
  /** MIME type, e.g. "image/jpeg", "video/mp4". */
  mimeType: string;
  /** "image" or "video". */
  type: string;
  /** When the photo was taken (epoch millis), or null when unknown. */
  dateTaken: number | null;
  /** When the file was added to the device (epoch millis). */
  dateAdded: number;
  /** File size in bytes. */
  size: number;
  /** Pixel width, or null when MediaStore does not report it. */
  width: number | null;
  /** Pixel height, or null when MediaStore does not report it. */
  height: number | null;
  /** Video duration in millis; null for images. */
  durationMs: number | null;
  /** Album name (BUCKET_DISPLAY_NAME), e.g. "Camera". */
  bucket: string | null;
  /** Path within shared storage, e.g. "DCIM/Camera/IMG_1234.jpg". */
  path: string | null;
}

/** GET /api/v1/media response: one page of items. */
export interface MediaListResponse {
  items: MediaItem[];
  /** Total items matching the filters (before pagination). */
  total: number;
  /** True when more items exist beyond this page. */
  hasMore: boolean;
  /** True when the app only has partial (selected-photos) access. */
  limitedAccess: boolean;
}

/** One album with its item count. */
export interface MediaBucketInfo {
  name: string;
  count: number;
}

/** GET /api/v1/media/buckets response. */
export interface MediaBucketsResponse {
  buckets: MediaBucketInfo[];
}

/** DELETE /api/v1/media/{id} response. */
export interface MediaDeleteResponse {
  /** True only when the file was actually deleted. */
  deleted: boolean;
  /**
   * True when Android needs a system confirmation the server cannot
   * show — the file is still there; delete it from the phone itself.
   */
  needsConfirmation: boolean;
  /** Human-readable detail, e.g. why a delete did not happen. */
  message: string | null;
}

/**
 * Short-lived token for one resource (a media stream/thumbnail or a file
 * download). Lets <img>, <video> and <iframe> elements and plain anchor
 * downloads fetch a resource the browser could not otherwise authorise
 * (those elements cannot send an Authorization header). Bound to one
 * resource, expires within minutes, and never carries session privileges.
 */
export interface ViewTokenResponse {
  /** The token, sent as ?t=... on the resource URL. */
  token: string;
  /** Epoch millis the token expires. */
  expiresAt: number;
  /** The resource this token unlocks, e.g. "media:123". */
  resource: string;
}

// ------------------------------------------------------------------
// File Manager (Phase 3): Storage Access Framework folders
// ------------------------------------------------------------------

/** One folder the user granted via the system folder picker. */
export interface FileRootInfo {
  /** Room row id; used as the `root` parameter on file endpoints. */
  id: number;
  /** User-facing folder name, e.g. "Downloads". */
  displayName: string;
  /** Epoch millis the folder was granted. */
  grantedAt: number;
}

/** GET /api/v1/files/roots response. */
export interface FileRootsResponse {
  roots: FileRootInfo[];
}

/** One file or folder inside a granted root. */
export interface FileEntry {
  /** File or folder name (single segment, no slashes). */
  name: string;
  /** "file" or "dir". */
  type: string;
  /** Size in bytes (0 for directories). */
  size: number;
  /** Last-modified time (epoch millis). */
  modified: number;
  /** MIME type for files; null for directories and unknown types. */
  mimeType: string | null;
}

/** GET /api/v1/files response: one folder's listing. */
export interface FileListResponse {
  /** The granted root this listing belongs to. */
  root: FileRootInfo;
  /** Relative path within the root ("" for the root itself). */
  path: string;
  /** Entries, directories first, then alphabetical. */
  items: FileEntry[];
}

/** One file uploaded by POST /api/v1/files/upload. */
export interface UploadedFileInfo {
  name: string;
  size: number;
}

/** POST /api/v1/files/upload response. */
export interface FileUploadResponse {
  uploaded: UploadedFileInfo[];
}

/** POST /api/v1/files/mkdir body. */
export interface MkdirRequest {
  /** Granted-root id. */
  root: number;
  /** Relative path of the parent folder ("" for the root). */
  path: string;
  /** Name of the folder to create. */
  name: string;
}

/** POST /api/v1/files/rename body. */
export interface RenameRequest {
  /** Granted-root id. */
  root: number;
  /** Relative path of the item to rename. */
  path: string;
  /** New name (single segment). */
  newName: string;
  /** Must be true — the dashboard asks the user to confirm first. */
  confirm: boolean;
}

/** POST /api/v1/files/view-token body. */
export interface FileViewTokenRequest {
  /** Granted-root id. */
  root: number;
  /** Relative path of the file to preview or download. */
  path: string;
}

// ------------------------------------------------------------------
// Smart Search (Phase 4): on-device semantic photo search
// ------------------------------------------------------------------

/** One search hit: the media item plus its cosine similarity (0..1). */
export interface SearchResultItem {
  item: MediaItem;
  score: number;
}

/** GET /api/v1/media/search response. */
export interface MediaSearchResponse {
  /** Ranked matches, best first. Empty when nothing matches. */
  results: SearchResultItem[];
  /** Photos currently indexed (have an embedding). */
  indexedCount: number;
  /** Photos in the library (per MediaStore). */
  totalCount: number;
  /**
   * True when the index is empty — the dashboard prompts the user to
   * build the index from the phone app.
   */
  indexEmpty: boolean;
}

/** GET /api/v1/search/status response: model + index readiness. */
export interface SearchStatusResponse {
  /** "not_downloaded" | "downloading" | "ready" | "error". */
  modelState: string;
  /** Download progress 0..1 while downloading, else null. */
  modelDownloadProgress: number | null;
  /** Photos currently indexed (have an embedding). */
  indexedCount: number;
  /** Photos in the library (per MediaStore). */
  totalCount: number;
  /** "idle" | "indexing" | "completed" | "cancelled" | "failed". */
  indexingState: string;
  /** Photos skipped (unreadable thumbnails) in the last completed run. */
  indexingSkipped: number;
  /** Model version when ready, else null. */
  modelVersion: string | null;
  /** Human-readable detail when modelState or indexingState is an error. */
  error: string | null;
}

/** API endpoints (relative to the dashboard origin). */
export const API = {
  status: '/api/v1/status',
  deviceInfo: '/api/v1/device/info',
  pairRequest: '/api/v1/auth/pair/request',
  pairStatus: '/api/v1/auth/pair/status',
  login: '/api/v1/auth/login',
  loginStatus: '/api/v1/auth/login/status',
  logout: '/api/v1/auth/logout',
  sessions: '/api/v1/auth/sessions',
  revokeAll: '/api/v1/auth/revoke-all',
  media: '/api/v1/media',
  mediaBuckets: '/api/v1/media/buckets',
  mediaItem: (id: number) => `/api/v1/media/${id}`,
  mediaThumb: (id: number) => `/api/v1/media/${id}/thumb`,
  mediaStream: (id: number) => `/api/v1/media/${id}/stream`,
  mediaViewToken: (id: number) => `/api/v1/media/${id}/view-token`,
  mediaSearch: '/api/v1/media/search',
  searchStatus: '/api/v1/search/status',
  fileRoots: '/api/v1/files/roots',
  files: '/api/v1/files',
  fileDownload: '/api/v1/files/download',
  fileUpload: '/api/v1/files/upload',
  fileMkdir: '/api/v1/files/mkdir',
  fileRename: '/api/v1/files/rename',
  fileViewToken: '/api/v1/files/view-token',
} as const;
