package com.phantom.server

import kotlinx.serialization.Serializable

/**
 * API v1 response models. These are the wire contract shared with the
 * React dashboard — keep them in sync with
 * `shared/api-contracts/api-v1.ts`. Every field is populated from a real
 * Android API at request time; nothing here is hardcoded or fabricated.
 */

/** GET /api/v1/status — is the server up, and since when. */
@Serializable
data class StatusResponse(
    /** Always "ok" when this response is served. */
    val status: String,
    /** Application name, "PHANTOM". */
    val app: String,
    /** Application version, e.g. "0.1.0". */
    val version: String,
    /** Epoch millis when the embedded server started. */
    val serverStartedAt: Long,
    /** Milliseconds since the embedded server started. */
    val serverUptimeMillis: Long,
    /** Milliseconds since the device booted (SystemClock.elapsedRealtime). */
    val deviceUptimeMillis: Long,
)

/** Battery state from BatteryManager. */
@Serializable
data class BatteryInfo(
    /** Charge level 0–100, or -1 when Android cannot report it. */
    val percent: Int,
    /** True while charging or fully charged. */
    val charging: Boolean,
    /** "ac" | "usb" | "wireless" | "none" | "unknown". */
    val chargingSource: String,
)

/** One storage volume, in bytes. */
@Serializable
data class StorageInfo(
    /** Total bytes on the volume. */
    val totalBytes: Long,
    /** Bytes available to the app on the volume. */
    val availableBytes: Long,
    /** Human-readable label, e.g. "Internal storage". */
    val label: String,
)

/** GET /api/v1/device/info — live device facts from Android APIs. */
@Serializable
data class DeviceInfoResponse(
    /** e.g. "moto g96 5G" (Build.MODEL). */
    val model: String,
    /** e.g. "motorola" (Build.MANUFACTURER). */
    val manufacturer: String,
    /** Device codename (Build.DEVICE). */
    val device: String,
    /** Android release, e.g. "16" (Build.VERSION.RELEASE). */
    val androidVersion: String,
    /** SDK level, e.g. 36 (Build.VERSION.SDK_INT). */
    val sdkInt: Int,
    val battery: BatteryInfo,
    /** App-data partition (StatFs on the data directory). */
    val internalStorage: StorageInfo,
    /** Shared storage volume (StorageStatsManager), or null when
     *  Android cannot report it. */
    val externalStorage: StorageInfo? = null,
)

/** Error body returned for unknown routes and server failures. */
@Serializable
data class ErrorResponse(
    val error: String,
    val message: String,
)

/** Generic success body for endpoints with nothing to return. */
@Serializable
data class OkResponse(
    val ok: Boolean = true,
)

/** POST /api/v1/auth/pair/request body. */
@Serializable
data class PairRequest(
    /** The 6-digit pairing code shown by the phone app. */
    val code: String,
    /** Human-readable client description, e.g. "Chrome · Windows". */
    val clientLabel: String? = null,
)

/** POST /api/v1/auth/pair/request response: pairing awaits approval. */
@Serializable
data class PairResponse(
    val pairingId: String,
    /** Always "pending_approval" for this response. */
    val status: String,
    /** Epoch millis the approval window closes. */
    val expiresAt: Long,
)

/** GET /api/v1/auth/pair/status response. */
@Serializable
data class PairStatusResponse(
    val pairingId: String,
    /** "pending_approval" | "approved" | "denied" | "expired". */
    val status: String,
    /** Session token, present only while status is "approved". */
    val token: String? = null,
    /** Epoch millis the approval window closes. */
    val expiresAt: Long,
)

/** POST /api/v1/auth/login body (Phase 5, remote login). */
@Serializable
data class LoginRequest(
    /** The login password set in the phone app. */
    val password: String,
    /**
     * 6-digit authenticator code, or a single-use backup code —
     * required when 2FA is enabled, ignored otherwise.
     */
    val totp: String? = null,
    /** Human-readable client description, e.g. "Chrome · Windows". */
    val clientLabel: String? = null,
)

/** POST /api/v1/auth/login response: a session, like a pairing. */
@Serializable
data class LoginResponse(
    /** Session token (store it; the browser sends it as a Bearer token). */
    val token: String,
    /** Epoch millis the session expires (30 days after login). */
    val expiresAt: Long,
    /** Unused backup codes left, or null when 2FA is off. */
    val backupCodesRemaining: Int? = null,
    /** True when a backup code (not the authenticator) was used. */
    val usedBackupCode: Boolean = false,
)

/** GET /api/v1/auth/login/status response: what the login page shows. */
@Serializable
data class LoginStatusResponse(
    /** A login password has been set in the phone app. */
    val passwordSet: Boolean,
    /** A TOTP second factor is enabled. */
    val totpEnabled: Boolean,
)

/** One active client session (the token itself is never exposed). */
@Serializable
data class SessionInfo(
    val id: Long,
    val clientLabel: String,
    /** Epoch millis the session was created. */
    val createdAt: Long,
    /** Epoch millis the session expires (30 days after creation). */
    val expiresAt: Long,
    /** Epoch millis the session was last used. */
    val lastSeenAt: Long,
    /** True for the session making this request. */
    val isCurrent: Boolean,
    /**
     * Remote host that created the session (Phase 5), or null for
     * pre-Phase 5 rows. Behind the public relay this is the relay's
     * address unless the relay forwards the real client IP.
     */
    val createdFromIp: String? = null,
    /**
     * How the session was created (Phase 5): "pairing"
     * (phone-approved pairing), "login" (password + 2FA) or
     * "backup_code" (password + a single-use backup code). Null for
     * pre-Phase 5 rows, which read as pairing sessions.
     */
    val createdVia: String? = null,
)

/** GET /api/v1/auth/sessions response. */
@Serializable
data class SessionsResponse(
    val sessions: List<SessionInfo>,
)

/** POST /api/v1/auth/revoke-all response. */
@Serializable
data class RevokeAllResponse(
    /** How many sessions were revoked (including the caller's). */
    val revokedCount: Int,
)

// ------------------------------------------------------------------
// Gallery (Phase 3): MediaStore photos and videos
// ------------------------------------------------------------------

/** One photo or video from MediaStore. */
@Serializable
data class MediaItem(
    /** MediaStore row id. */
    val id: Long,
    /** File name, e.g. "IMG_20261122_123456.jpg". */
    val name: String,
    /** MIME type, e.g. "image/jpeg", "video/mp4". */
    val mimeType: String,
    /** "image" or "video". */
    val type: String,
    /** When the photo was taken (epoch millis), or null when unknown. */
    val dateTaken: Long? = null,
    /** When the file was added to the device (epoch millis). */
    val dateAdded: Long,
    /** File size in bytes. */
    val size: Long,
    /** Pixel width, or null when MediaStore does not report it. */
    val width: Int? = null,
    /** Pixel height, or null when MediaStore does not report it. */
    val height: Int? = null,
    /** Video duration in millis; null for images. */
    val durationMs: Long? = null,
    /** Album name (BUCKET_DISPLAY_NAME), e.g. "Camera". */
    val bucket: String? = null,
    /**
     * Path within shared storage (RELATIVE_PATH + name),
     * e.g. "DCIM/Camera/IMG_1234.jpg".
     */
    val path: String? = null,
)

/** GET /api/v1/media response: one page of items. */
@Serializable
data class MediaListResponse(
    val items: List<MediaItem>,
    /** Total items matching the filters (before pagination). */
    val total: Int,
    /** True when more items exist beyond this page. */
    val hasMore: Boolean,
    /** True when the app only has partial (selected-photos) access. */
    val limitedAccess: Boolean,
)

/** One album with its item count. */
@Serializable
data class MediaBucketInfo(
    val name: String,
    val count: Int,
)

/** GET /api/v1/media/buckets response. */
@Serializable
data class MediaBucketsResponse(
    val buckets: List<MediaBucketInfo>,
)

/** DELETE /api/v1/media/{id} response. */
@Serializable
data class MediaDeleteResponse(
    /** True only when the file was actually deleted. */
    val deleted: Boolean,
    /**
     * True when Android needs a system confirmation the server cannot
     * show — the file is still there; delete it from the phone itself.
     */
    val needsConfirmation: Boolean = false,
    /** Human-readable detail, e.g. why a delete did not happen. */
    val message: String? = null,
)

/**
 * Short-lived token for one resource (a media stream/thumbnail or a file
 * download). Lets <img>, <video> and <iframe> elements and plain anchor
 * downloads fetch a resource the browser could not otherwise authorise
 * (those elements cannot send an Authorization header). Bound to one
 * resource, expires within minutes, and never carries session privileges.
 */
@Serializable
data class ViewTokenResponse(
    /** The token, sent as ?t=... on the resource URL. */
    val token: String,
    /** Epoch millis the token expires. */
    val expiresAt: Long,
    /** The resource this token unlocks, e.g. "media:123". */
    val resource: String,
)

// ------------------------------------------------------------------
// File Manager (Phase 3): Storage Access Framework folders
// ------------------------------------------------------------------

/** One folder the user granted via the system folder picker. */
@Serializable
data class FileRootInfo(
    /** Room row id; used as the `root` parameter on file endpoints. */
    val id: Long,
    /** User-facing folder name, e.g. "Downloads". */
    val displayName: String,
    /** Epoch millis the folder was granted. */
    val grantedAt: Long,
)

/** GET /api/v1/files/roots response. */
@Serializable
data class FileRootsResponse(
    val roots: List<FileRootInfo>,
)

/** One file or folder inside a granted root. */
@Serializable
data class FileEntry(
    /** File or folder name (single segment, no slashes). */
    val name: String,
    /** "file" or "dir". */
    val type: String,
    /** Size in bytes (0 for directories). */
    val size: Long,
    /** Last-modified time (epoch millis). */
    val modified: Long,
    /** MIME type for files; null for directories and unknown types. */
    val mimeType: String? = null,
)

/** GET /api/v1/files response: one folder's listing. */
@Serializable
data class FileListResponse(
    /** The granted root this listing belongs to. */
    val root: FileRootInfo,
    /** Relative path within the root ("" for the root itself). */
    val path: String,
    /** Entries, directories first, then alphabetical. */
    val items: List<FileEntry>,
)

/** One file uploaded by POST /api/v1/files/upload. */
@Serializable
data class UploadedFileInfo(
    val name: String,
    val size: Long,
)

/** POST /api/v1/files/upload response. */
@Serializable
data class FileUploadResponse(
    val uploaded: List<UploadedFileInfo>,
)

/** POST /api/v1/files/mkdir body. */
@Serializable
data class MkdirRequest(
    /** Granted-root id. */
    val root: Long,
    /** Relative path of the parent folder ("" for the root). */
    val path: String = "",
    /** Name of the folder to create. */
    val name: String,
)

/** POST /api/v1/files/rename body. */
@Serializable
data class RenameRequest(
    /** Granted-root id. */
    val root: Long,
    /** Relative path of the item to rename. */
    val path: String,
    /** New name (single segment). */
    val newName: String,
    /** Must be true — the dashboard asks the user to confirm first. */
    val confirm: Boolean = false,
)

/** POST /api/v1/files/view-token body. */
@Serializable
data class FileViewTokenRequest(
    /** Granted-root id. */
    val root: Long,
    /** Relative path of the file to preview or download. */
    val path: String,
)

// ------------------------------------------------------------------
// Smart Search (Phase 4): on-device semantic photo search
// ------------------------------------------------------------------

/** One search hit: the media item plus its cosine similarity (0..1). */
@Serializable
data class SearchResultItem(
    val item: MediaItem,
    val score: Float,
)

/** GET /api/v1/media/search response. */
@Serializable
data class MediaSearchResponse(
    /** Ranked matches, best first. Empty when nothing matches. */
    val results: List<SearchResultItem>,
    /** Photos currently indexed (have an embedding). */
    val indexedCount: Int,
    /** Photos in the library (per MediaStore). */
    val totalCount: Int,
    /**
     * True when the index is empty — the dashboard prompts the user to
     * build the index from the phone app.
     */
    val indexEmpty: Boolean = false,
)

/** GET /api/v1/search/status response: model + index readiness. */
@Serializable
data class SearchStatusResponse(
    /** "not_downloaded" | "downloading" | "ready" | "error". */
    val modelState: String,
    /** Download progress 0..1 while downloading, else null. */
    val modelDownloadProgress: Float? = null,
    /** Photos currently indexed (have an embedding). */
    val indexedCount: Int,
    /** Photos in the library (per MediaStore). */
    val totalCount: Int,
    /** "idle" | "indexing" | "completed" | "cancelled" | "failed". */
    val indexingState: String,
    /** Photos skipped (unreadable thumbnails) in the last completed run. */
    val indexingSkipped: Int = 0,
    /** Model version when ready, else null. */
    val modelVersion: String? = null,
    /** Human-readable detail when modelState or indexingState is an error. */
    val error: String? = null,
)
