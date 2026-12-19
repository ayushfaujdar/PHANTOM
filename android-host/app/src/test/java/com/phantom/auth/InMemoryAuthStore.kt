package com.phantom.auth

/**
 * In-memory [AuthStore] for JVM unit tests. Room needs the Android
 * framework, so the real [RoomAuthStore] cannot run on the JVM; this
 * implementation keeps the same semantics (auto-increment ids, revoke
 * filtering) in plain maps.
 */
class InMemoryAuthStore : AuthStore {

    private val sessions = mutableMapOf<Long, ClientSession>()
    private val audits = mutableListOf<Triple<String, String?, Long>>()
    private var nextId = 1L

    /** Login credentials (Phase 5); null until set. */
    private var credentials: SecurityCredentials? = null

    /** Backup-code hash → usedAt (null while unused). */
    private val backupCodes = mutableMapOf<String, Long?>()

    override suspend fun createClientSession(session: ClientSession): Long {
        val id = nextId++
        sessions[id] = session.copy(id = id)
        return id
    }

    override suspend fun findClientSessionByTokenHash(tokenHash: String): ClientSession? {
        return sessions.values.firstOrNull { it.tokenHash == tokenHash }
    }

    override suspend fun listClientSessions(): List<ClientSession> {
        return sessions.values.sortedByDescending { it.createdAt }
    }

    override suspend fun revokeClientSession(id: Long, at: Long) {
        sessions[id]?.let { sessions[id] = it.copy(revokedAt = at) }
    }

    override suspend fun revokeAllClientSessions(at: Long): Int {
        var count = 0
        sessions.keys.toList().forEach { id ->
            val session = sessions[id]!!
            if (session.revokedAt == null) {
                sessions[id] = session.copy(revokedAt = at)
                count++
            }
        }
        return count
    }

    override suspend fun touchClientSession(id: Long, at: Long) {
        sessions[id]?.let { sessions[id] = it.copy(lastSeenAt = at) }
    }

    override suspend fun insertAudit(event: String, detail: String?, at: Long) {
        audits += Triple(event, detail, at)
    }

    override suspend fun getSecurityCredentials(): SecurityCredentials? = credentials

    override suspend fun saveSecurityCredentials(credentials: SecurityCredentials) {
        this.credentials = credentials
    }

    override suspend fun addBackupCodes(hashes: List<String>, createdAt: Long) {
        hashes.forEach { backupCodes.putIfAbsent(it, null) }
    }

    override suspend fun consumeBackupCode(codeHash: String, at: Long): Boolean {
        if (!backupCodes.containsKey(codeHash)) return false // unknown code
        if (backupCodes[codeHash] != null) return false // already used
        backupCodes[codeHash] = at
        return true
    }

    override suspend fun clearBackupCodes() {
        backupCodes.clear()
    }

    override suspend fun countUnusedBackupCodes(): Int {
        return backupCodes.values.count { it == null }
    }

    /** Audit event names, in insertion order (for assertions). */
    fun auditEvents(): List<String> = audits.map { it.first }

    /** Audit details, in insertion order (for assertions). */
    fun auditDetails(): List<String?> = audits.map { it.second }
}
