package com.phantom.auth

import com.phantom.database.AuditLogEntity
import com.phantom.database.BackupCodeEntity
import com.phantom.database.PhantomDatabase
import com.phantom.database.SecurityCredentialsEntity
import com.phantom.database.SessionEntity
import com.phantom.server.PhantomServer

/**
 * [AuthStore] backed by Room. Client sessions live in the `sessions`
 * table with kind = "client" (see [SessionEntity]); server-run rows
 * (kind = "server_run") are untouched by every query here.
 */
class RoomAuthStore(private val db: PhantomDatabase) : AuthStore {

    override suspend fun createClientSession(session: ClientSession): Long {
        return db.sessionDao().insert(
            SessionEntity(
                startedAt = session.createdAt,
                endedAt = null,
                serverPort = PhantomServer.DEFAULT_PORT,
                kind = SessionEntity.KIND_CLIENT,
                tokenHash = session.tokenHash,
                clientLabel = session.clientLabel,
                expiresAt = session.expiresAt,
                lastSeenAt = session.lastSeenAt,
                revokedAt = null,
                createdFromIp = session.createdFromIp,
                createdVia = session.createdVia,
            ),
        )
    }

    override suspend fun findClientSessionByTokenHash(tokenHash: String): ClientSession? {
        return db.sessionDao().findClientByTokenHash(tokenHash)?.toClientSession()
    }

    override suspend fun listClientSessions(): List<ClientSession> {
        return db.sessionDao().listClientSessions().mapNotNull { it.toClientSession() }
    }

    override suspend fun revokeClientSession(id: Long, at: Long) {
        db.sessionDao().revokeClientSession(id, at)
    }

    override suspend fun revokeAllClientSessions(at: Long): Int {
        return db.sessionDao().revokeAllClientSessions(at)
    }

    override suspend fun touchClientSession(id: Long, at: Long) {
        db.sessionDao().touchClientSession(id, at)
    }

    override suspend fun insertAudit(event: String, detail: String?, at: Long) {
        db.auditLogDao().insert(AuditLogEntity(timestamp = at, event = event, detail = detail))
    }

    override suspend fun getSecurityCredentials(): SecurityCredentials? {
        return db.securityCredentialsDao().get()?.toDomain()
    }

    override suspend fun saveSecurityCredentials(credentials: SecurityCredentials) {
        db.securityCredentialsDao().upsert(credentials.toEntity())
    }

    override suspend fun addBackupCodes(hashes: List<String>, createdAt: Long) {
        db.backupCodeDao().insertAll(
            hashes.map { BackupCodeEntity(codeHash = it, createdAt = createdAt) },
        )
    }

    override suspend fun consumeBackupCode(codeHash: String, at: Long): Boolean {
        return db.backupCodeDao().consume(codeHash, at) == 1
    }

    override suspend fun clearBackupCodes() {
        db.backupCodeDao().clearAll()
    }

    override suspend fun countUnusedBackupCodes(): Int {
        return db.backupCodeDao().countUnused()
    }

    /** Maps a "client" row to the domain model; null for malformed rows. */
    private fun SessionEntity.toClientSession(): ClientSession? {
        val hash = tokenHash ?: return null
        val label = clientLabel ?: return null
        val expires = expiresAt ?: return null
        val lastSeen = lastSeenAt ?: return null
        return ClientSession(
            id = id,
            tokenHash = hash,
            clientLabel = label,
            createdAt = startedAt,
            expiresAt = expires,
            lastSeenAt = lastSeen,
            revokedAt = revokedAt,
            createdFromIp = createdFromIp,
            createdVia = createdVia,
        )
    }

    private fun SecurityCredentialsEntity.toDomain(): SecurityCredentials {
        return SecurityCredentials(
            passwordHash = passwordHash,
            passwordChangedAt = passwordChangedAt,
            totpSecretCiphertext = totpSecretCiphertext,
            totpEnabled = totpEnabled,
            totpEnabledAt = totpEnabledAt,
            lastLoginAt = lastLoginAt,
            lastLoginIp = lastLoginIp,
        )
    }

    private fun SecurityCredentials.toEntity(): SecurityCredentialsEntity {
        return SecurityCredentialsEntity(
            id = 1,
            passwordHash = passwordHash,
            passwordChangedAt = passwordChangedAt,
            totpSecretCiphertext = totpSecretCiphertext,
            totpEnabled = totpEnabled,
            totpEnabledAt = totpEnabledAt,
            lastLoginAt = lastLoginAt,
            lastLoginIp = lastLoginIp,
        )
    }
}
