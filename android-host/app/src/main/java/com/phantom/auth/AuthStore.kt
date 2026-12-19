package com.phantom.auth

/**
 * Persistence for auth state. The production implementation
 * ([RoomAuthStore]) uses Room; JVM unit tests use an in-memory
 * implementation, because Room needs the Android framework.
 *
 * Only token HASHES are persisted — a raw token must never reach this
 * interface.
 */
interface AuthStore {

    /** Inserts a client session; returns its row id. */
    suspend fun createClientSession(session: ClientSession): Long

    /** Finds a client session by its token hash, or null. */
    suspend fun findClientSessionByTokenHash(tokenHash: String): ClientSession?

    /** All client sessions, newest first (active and revoked). */
    suspend fun listClientSessions(): List<ClientSession>

    /** Marks one client session revoked at [at]. */
    suspend fun revokeClientSession(id: Long, at: Long)

    /** Marks every unrevoked client session revoked at [at]. Returns the count. */
    suspend fun revokeAllClientSessions(at: Long): Int

    /** Updates a session's last-seen timestamp. */
    suspend fun touchClientSession(id: Long, at: Long)

    /** Appends one audit-log entry. Detail must never contain a secret. */
    suspend fun insertAudit(event: String, detail: String?, at: Long)

    // --- Remote-login credentials (Phase 5) ---

    /** The single login-credentials row, or null when nothing is set up. */
    suspend fun getSecurityCredentials(): SecurityCredentials?

    /** Stores the login-credentials row (insert or replace). */
    suspend fun saveSecurityCredentials(credentials: SecurityCredentials)

    /** Adds a set of backup-code hashes (created at [createdAt]). */
    suspend fun addBackupCodes(hashes: List<String>, createdAt: Long)

    /**
     * Spends one backup code: true when the hash existed and was still
     * unused (now marked used at [at]), false otherwise.
     */
    suspend fun consumeBackupCode(codeHash: String, at: Long): Boolean

    /** Deletes every backup code (2FA reset / regeneration). */
    suspend fun clearBackupCodes()

    /** How many backup codes are still unused. */
    suspend fun countUnusedBackupCodes(): Int
}
