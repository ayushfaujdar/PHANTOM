package com.phantom.database

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room entities for Phase 1. The database stores metadata and audit
 * records only — never copies of the user's media or message content.
 *
 * Later phases add: media metadata, contacts metadata, notifications,
 * WhatsApp notification events, files metadata, call history, SMS records
 * (each behind its own migration — see [Migrations]). The planned Smart
 * Search module (after Gallery) adds a media-embeddings table holding
 * on-device CLIP-style embedding vectors per photo, keyed by MediaStore id.
 */

/**
 * This device, as the server knows it. Single row (id = 1); created on
 * first server start and updated on each start.
 */
@Entity(tableName = "devices")
data class DeviceEntity(
    @PrimaryKey val id: Int = 1,
    /** Stable install identifier (random UUID, generated once). */
    val deviceId: String,
    val model: String,
    val manufacturer: String,
    val androidVersion: String,
    val firstSeenAt: Long,
    val lastSeenAt: Long,
)

/**
 * One embedded-server run (kind = "server_run", Phase 1) or one
 * authenticated browser session (kind = "client", Phase 2).
 *
 * Server-run rows: created when the foreground service starts the
 * server, closed (endedAt set) when it stops. A row with a null endedAt
 * means the process died without a clean stop.
 *
 * Client rows: created when the phone owner approves a pairing. The
 * `tokenHash` column holds the SHA-256 hash of the session token — the
 * raw token is never stored. `startedAt` is the creation time and
 * `endedAt` stays null; expiry and revocation use `expiresAt` and
 * `revokedAt` instead.
 */
@Entity(
    tableName = "sessions",
    // The token-hash index is created by MIGRATION_1_2 and declared here
    // so Room's schema validation agrees with the migrated database.
    indices = [Index(value = ["tokenHash"], name = "index_sessions_tokenHash")],
)
data class SessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val startedAt: Long,
    val endedAt: Long? = null,
    val serverPort: Int,
    /**
     * "server_run" or "client" (see companion). The SQL default must
     * match MIGRATION_1_2's ADD COLUMN exactly, or Room's schema
     * validation rejects the migrated database on open.
     */
    @ColumnInfo(defaultValue = "'server_run'")
    val kind: String = KIND_SERVER_RUN,
    /** SHA-256 hex of the session token (client sessions only). */
    val tokenHash: String? = null,
    /** Human-readable client description (client sessions only). */
    val clientLabel: String? = null,
    /** Epoch millis the session expires (client sessions only). */
    val expiresAt: Long? = null,
    /** Epoch millis the session was last used (client sessions only). */
    val lastSeenAt: Long? = null,
    /** Epoch millis the session was revoked, or null (client only). */
    val revokedAt: Long? = null,
    /**
     * Remote host that created the session (client sessions only, Phase
     * 5) — the browser's IP as the server saw it. Behind the public
     * relay this is the relay's address unless the relay forwards the
     * real client IP; shown on the Sessions card as "From …".
     */
    val createdFromIp: String? = null,
    /**
     * How the session was created (client sessions only, Phase 5):
     * "pairing" (phone-approved pairing), "login" (password + 2FA) or
     * "backup_code" (password + a single-use backup code). Rows from
     * before Phase 5 have null here and read as pairing sessions.
     */
    val createdVia: String? = null,
) {
    companion object {
        /** A server run (Phase 1 rows). */
        const val KIND_SERVER_RUN = "server_run"

        /** An authenticated browser session (Phase 2 rows). */
        const val KIND_CLIENT = "client"
    }
}

/**
 * Append-only audit trail for security-relevant events: server starts and
 * stops in Phase 1; logins, pairing, permission grants and destructive
 * actions in later phases. Never overwritten, only pruned by explicit
 * user action (Security & Settings, later phase).
 */
@Entity(tableName = "audit_logs")
data class AuditLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestamp: Long,
    /** Machine-readable event name, e.g. "server_started". */
    val event: String,
    /** Free-form detail, e.g. "port=8081". Never contains secrets. */
    val detail: String? = null,
)

/**
 * A folder the user granted via the system folder picker (Phase 3, File
 * Manager). The tree URI is the only thing stored — the folder's contents
 * are read live through SAF, never copied into the database.
 *
 * The URI permission itself lives with Android (persisted via
 * takePersistableUriPermission when the user picks the folder); this row
 * just remembers which folders were granted so the server can list them.
 * If the user revokes the grant in system settings, the row survives but
 * SAF calls fail — the repository reports AccessRevoked and the user
 * re-grants from the app.
 */
@Entity(
    tableName = "file_roots",
    indices = [Index(value = ["uri"], unique = true, name = "index_file_roots_uri")],
)
data class FileRootEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** SAF tree URI, e.g. content://com.android.externalstorage.documents/tree/primary%3ADownload. */
    val uri: String,
    /** User-facing folder name, e.g. "Downloads". */
    val displayName: String,
    /** Epoch millis the folder was granted. */
    val grantedAt: Long,
)

/**
 * One stored image embedding (Phase 4, Smart Search). The embedding is
 * the L2-normalised 512-float vector the on-device MobileCLIP model
 * produced for the photo's thumbnail, serialised as little-endian
 * float32 bytes (512 × 4 = 2,048 bytes per photo).
 *
 * `dateMs` and `type` are denormalised copies of the MediaStore
 * metadata (effective date = dateTaken ?: dateAdded; "image" | "video")
 * so a search can apply date/type filters without touching MediaStore
 * at query time. Those fields never change for an existing photo, so
 * the copy cannot go stale; if the photo is deleted, the row is
 * pruned (at index start, and opportunistically at search time when
 * the media lookup returns null).
 */
@Entity(tableName = "media_embeddings")
data class MediaEmbeddingEntity(
    @PrimaryKey val mediaId: Long,
    val embedding: ByteArray,
    val modelVersion: String,
    val indexedAt: Long,
    val dateMs: Long,
    val type: String,
) {
    // ByteArray needs content-based equality (data class default is
    // reference equality), otherwise two rows with the same bytes
    // would compare unequal.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MediaEmbeddingEntity) return false
        return mediaId == other.mediaId &&
            embedding.contentEquals(other.embedding) &&
            modelVersion == other.modelVersion &&
            indexedAt == other.indexedAt &&
            dateMs == other.dateMs &&
            type == other.type
    }

    override fun hashCode(): Int {
        var result = mediaId.hashCode()
        result = 31 * result + embedding.contentHashCode()
        result = 31 * result + modelVersion.hashCode()
        result = 31 * result + indexedAt.hashCode()
        result = 31 * result + dateMs.hashCode()
        result = 31 * result + type.hashCode()
        return result
    }
}

/**
 * Remote-login credentials (Phase 5). Single row (id = 1); created on
 * first password setup and updated in place.
 *
 * The password is stored ONLY as its PBKDF2 hash string (see
 * PasswordHasher) — the plaintext never reaches this table. The TOTP
 * secret is stored encrypted with the Keystore-backed protector (see
 * SecretProtector); the ciphertext alone is useless without the
 * Keystore key. Backup codes live in their own table ([BackupCodeEntity]).
 */
@Entity(tableName = "security_credentials")
data class SecurityCredentialsEntity(
    @PrimaryKey val id: Int = 1,
    /** PBKDF2 hash string, or null when no password is set yet. */
    val passwordHash: String? = null,
    /** Epoch millis the password was last set or changed, or null. */
    val passwordChangedAt: Long? = null,
    /** Keystore-encrypted TOTP secret (Base64), or null. */
    val totpSecretCiphertext: String? = null,
    /** True once 2FA enrollment is confirmed. */
    val totpEnabled: Boolean = false,
    /** Epoch millis 2FA was enabled, or null. */
    val totpEnabledAt: Long? = null,
    /** Epoch millis of the last successful password login, or null. */
    val lastLoginAt: Long? = null,
    /** Remote host of the last successful password login, or null. */
    val lastLoginIp: String? = null,
)

/**
 * One single-use backup code (Phase 5). Only the SHA-256 hash of the
 * normalised code is stored — the plaintext exists only when the set
 * is generated and shown to the user once. A used code keeps its row
 * (with [usedAt] set) so it can never be used twice.
 */
@Entity(tableName = "backup_codes")
data class BackupCodeEntity(
    /** SHA-256 hex of the normalised code (see BackupCodes). */
    @PrimaryKey val codeHash: String,
    /** Epoch millis the code was generated. */
    val createdAt: Long,
    /** Epoch millis the code was spent, or null while unused. */
    val usedAt: Long? = null,
)
