package com.phantom.auth

import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Authentication for PHANTOM (Phase 2 pairing + Phase 5 password login):
 * pairing codes, Bearer session tokens, rate limiting, audit logging,
 * and — for the public route — password + TOTP login.
 *
 * How pairing works (Phase 2, the local path):
 * 1. The phone app calls [createPairingCode] and shows the 6-digit code
 *    as a QR code (dashboard URL + code) and as readable digits.
 * 2. The browser submits the code to POST /auth/pair/request. A valid,
 *    unexpired, unused code is consumed and becomes a [PendingPairing]
 *    awaiting approval — the code alone never yields a token.
 * 3. The phone owner taps Approve (or Deny) in the app. On approval a
 *    random 32-byte session token is created and its hash stored in Room.
 * 4. The browser polls GET /auth/pair/status and picks up the token,
 *    then sends it as `Authorization: Bearer <token>` on every API call.
 *
 * How password login works (Phase 5, the remote path):
 * 1. The owner sets a password in the phone app (Security card). Only
 *    its PBKDF2 hash is stored — never the plaintext.
 * 2. The owner may enrol a TOTP second factor (authenticator app) and
 *    receives 10 single-use backup codes, shown once.
 * 3. Any browser logs in at POST /auth/login with the password and a
 *    TOTP code (or a backup code) — no phone approval needed. Success
 *    returns a session token identical in form to a pairing token.
 * 4. Login errors never distinguish a wrong password from a wrong
 *    second factor: the wire error is always the generic invalid_login.
 *
 * Pairing codes and pending requests live in memory only: they expire
 * within minutes, and a server restart just means generating a fresh
 * code. Sessions and login credentials are durable (Room) and survive
 * restarts.
 *
 * @param store persistence for sessions, credentials and audit entries.
 * @param secretProtector encrypts the TOTP secret at rest (Keystore in
 *   production; a test fake on the JVM).
 * @param clock current epoch millis; injectable so tests can move time.
 */
class AuthService(
    private val store: AuthStore,
    private val secretProtector: SecretProtector,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    companion object {
        /** Pairing codes are usable for 5 minutes after creation. */
        const val PAIRING_CODE_TTL_MILLIS = 5 * 60 * 1000L

        /** A pairing request waits at most 5 minutes for approval. */
        const val PAIRING_APPROVAL_TTL_MILLIS = 5 * 60 * 1000L

        /** Browser sessions last 30 days, then the browser must re-pair. */
        const val SESSION_TTL_MILLIS = 30L * 24 * 60 * 60 * 1000

        /** Failed pairing attempts per client before a lockout. */
        const val MAX_FAILED_ATTEMPTS = 5

        /** Lockout after too many failed pairing attempts. */
        const val LOCKOUT_MILLIS = 15 * 60 * 1000L

        /** lastSeenAt is written at most once per hour per session, so
         *  the dashboard's 10-second polling does not hammer the DB. */
        const val LAST_SEEN_THROTTLE_MILLIS = 60 * 60 * 1000L

        /** Session tokens are "ph_" + base64url(32 random bytes). */
        const val TOKEN_PREFIX = "ph_"

        /** Session created by a phone-approved pairing (Phase 2). */
        const val CREATED_VIA_PAIRING = "pairing"

        /** Session created by password + TOTP login (Phase 5). */
        const val CREATED_VIA_LOGIN = "login"

        /** Session created by password + a backup code (Phase 5). */
        const val CREATED_VIA_BACKUP_CODE = "backup_code"

        /** SHA-256 hex of a token. Only hashes are ever stored or compared. */
        fun hashToken(rawToken: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(rawToken.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }

    private val secureRandom = SecureRandom()
    private val mutex = Mutex()

    /** Live pairing codes, keyed by the 6-digit code. */
    private data class CodeEntry(val pairingId: String, val expiresAt: Long)
    private val codes = mutableMapOf<String, CodeEntry>()

    /** Pairing requests awaiting (or having received) a decision. */
    private val pending = mutableMapOf<String, PendingPairing>()

    /** Failed pairing attempts per remote host, for rate limiting. */
    private data class FailureWindow(var count: Int, var windowStart: Long, var lockedUntil: Long)
    private val failures = mutableMapOf<String, FailureWindow>()

    /** Failed login attempts per remote host (Phase 5, separate from
     *  pairing failures so fat-fingered pairing codes cannot lock a
     *  login out, and vice versa). */
    private val loginFailures = mutableMapOf<String, FailureWindow>()

    /** Failed login attempts across all hosts (Phase 5 per-account
     *  lockout). There is only one account — this window counts every
     *  failed login no matter where it came from. */
    private var accountLoginFailures = FailureWindow(count = 0, windowStart = 0, lockedUntil = 0)

    /** TOTP secret of an enrollment in progress (in memory only — a
     *  restart just means starting enrollment again). */
    private var pendingTotpSecret: ByteArray? = null

    private val _pendingPairings = MutableStateFlow<List<PendingPairing>>(emptyList())

    /** Pairing requests currently awaiting approval, for the phone UI. */
    val pendingPairings: StateFlow<List<PendingPairing>> = _pendingPairings.asStateFlow()

    // ------------------------------------------------------------------
    // Pairing: phone side
    // ------------------------------------------------------------------

    /** Generates a fresh one-time pairing code for the phone UI to show. */
    suspend fun createPairingCode(): PairingCode {
        val now = clock()
        return mutex.withLock {
            pruneExpired(now)
            var code: String
            do {
                code = "%06d".format(secureRandom.nextInt(1_000_000))
            } while (codes.containsKey(code))
            val pairingId = randomId()
            val expiresAt = now + PAIRING_CODE_TTL_MILLIS
            codes[code] = CodeEntry(pairingId, expiresAt)
            PairingCode(code, pairingId, expiresAt)
        }
    }

    /** Cancels a pairing code and any pending request it created. */
    suspend fun cancelPairingCode(pairingId: String) {
        mutex.withLock {
            codes.entries.removeIf { it.value.pairingId == pairingId }
            val removed = pending.remove(pairingId)
            if (removed != null) {
                refreshPendingFlow()
                audit("pairing_cancelled", "pairing=${shortId(pairingId)}")
            }
        }
    }

    /** Approves a pending pairing; creates the session and its token. */
    suspend fun approvePairing(pairingId: String): Boolean {
        val now = clock()
        mutex.withLock {
            val request = pending[pairingId] ?: return false
            if (request.state != PairingState.AWAITING_APPROVAL) return false
            if (request.expiresAt <= now) {
                pending[pairingId] = request.copy(state = PairingState.EXPIRED)
                refreshPendingFlow()
                return false
            }
            val issued = try {
                createSession(
                    clientLabel = request.clientLabel,
                    remoteHost = request.remoteHost,
                    createdVia = CREATED_VIA_PAIRING,
                    now = now,
                )
            } catch (e: Exception) {
                // The session must be durable before the token is handed
                // out; if the write fails, the pairing fails.
                return false
            }
            pending[pairingId] = request.copy(
                state = PairingState.APPROVED,
                token = issued.second,
            )
            refreshPendingFlow()
            audit(
                "pairing_approved",
                "pairing=${shortId(pairingId)} client=${request.clientLabel}",
            )
            return true
        }
    }

    /** Denies a pending pairing; no token is ever issued for it. */
    suspend fun denyPairing(pairingId: String): Boolean {
        mutex.withLock {
            val request = pending[pairingId] ?: return false
            if (request.state != PairingState.AWAITING_APPROVAL) return false
            pending[pairingId] = request.copy(state = PairingState.DENIED)
            refreshPendingFlow()
            audit(
                "pairing_denied",
                "pairing=${shortId(pairingId)} client=${request.clientLabel}",
            )
            return true
        }
    }

    // ------------------------------------------------------------------
    // Pairing: browser side (public API endpoints)
    // ------------------------------------------------------------------

    /**
     * The browser submitted a pairing code. A valid code is consumed and
     * becomes a pending request awaiting the phone owner's approval.
     */
    suspend fun requestPairing(
        code: String,
        clientLabel: String,
        remoteHost: String,
    ): PairRequestResult {
        val now = clock()
        mutex.withLock {
            val window = failures[remoteHost]
            if (window != null && window.lockedUntil > now) {
                return PairRequestResult.RateLimited(
                    retryAfterSeconds = (window.lockedUntil - now) / 1000,
                )
            }
            // Look the code up BEFORE pruning: an expired code must be
            // reported as expired, not as invalid (pruning would delete
            // it first and lose the distinction).
            val entry = codes[code]
            if (entry == null) {
                pruneExpired(now)
                recordFailure(remoteHost, now)
                audit("pairing_failed", "reason=invalid_code host=$remoteHost")
                return PairRequestResult.Rejected("invalid_code")
            }
            if (entry.expiresAt <= now) {
                codes.remove(code)
                pruneExpired(now)
                recordFailure(remoteHost, now)
                audit("pairing_failed", "reason=expired_code host=$remoteHost")
                return PairRequestResult.Rejected("expired_code")
            }
            pruneExpired(now)
            // Single-use: the code is gone the moment it is accepted.
            codes.remove(code)
            failures.remove(remoteHost)
            val expiresAt = minOf(entry.expiresAt, now + PAIRING_APPROVAL_TTL_MILLIS)
            pending[entry.pairingId] = PendingPairing(
                pairingId = entry.pairingId,
                clientLabel = clientLabel,
                requestedAt = now,
                expiresAt = expiresAt,
                state = PairingState.AWAITING_APPROVAL,
                remoteHost = remoteHost,
            )
            refreshPendingFlow()
            audit(
                "pairing_requested",
                "pairing=${shortId(entry.pairingId)} client=$clientLabel",
            )
            return PairRequestResult.Pending(entry.pairingId, expiresAt)
        }
    }

    /** The browser polls for the outcome of its pairing request. */
    suspend fun pairingStatus(pairingId: String): PairingStatusResult {
        val now = clock()
        mutex.withLock {
            val request = pending[pairingId] ?: return PairingStatusResult.Unknown
            if (request.state == PairingState.AWAITING_APPROVAL && request.expiresAt <= now) {
                pending[pairingId] = request.copy(state = PairingState.EXPIRED)
                refreshPendingFlow()
                audit("pairing_expired", "pairing=${shortId(pairingId)}")
                return PairingStatusResult.Status(
                    PairingState.EXPIRED,
                    token = null,
                    expiresAt = request.expiresAt,
                )
            }
            // The token is returned on every poll while APPROVED (the
            // pairingId is a 128-bit random secret, so only the browser
            // that submitted the code can ask). The entry is pruned at
            // expiry, after which the token can no longer be picked up.
            return PairingStatusResult.Status(
                request.state,
                token = request.token,
                expiresAt = request.expiresAt,
            )
        }
    }

    // ------------------------------------------------------------------
    // Sessions
    // ------------------------------------------------------------------

    /**
     * Validates a Bearer token. Returns the session when the token is
     * known, unrevoked and unexpired; null otherwise. (Deliberately
     * silent: a revoked/expired token makes the dashboard poll with a
     * dead token every 10 s, and audit-logging each attempt would flood
     * the audit table. Pairing failures and lockouts are logged instead.)
     */
    suspend fun validateToken(rawToken: String): ClientSession? {
        if (!rawToken.startsWith(TOKEN_PREFIX)) return null
        val session = try {
            store.findClientSessionByTokenHash(hashToken(rawToken))
        } catch (_: Exception) {
            return null
        } ?: return null
        val now = clock()
        if (!session.isActive(now)) return null
        if (now - session.lastSeenAt > LAST_SEEN_THROTTLE_MILLIS) {
            try {
                store.touchClientSession(session.id, now)
            } catch (_: Exception) {
                // A failed last-seen update must not invalidate the call.
            }
        }
        return session
    }

    /** Revokes one session (logout from one browser). */
    suspend fun revokeSession(sessionId: Long) {
        val now = clock()
        try {
            store.revokeClientSession(sessionId, now)
            audit("session_revoked", "session=$sessionId")
        } catch (_: Exception) {
            // Best effort: the caller already discarded its token.
        }
    }

    /** Revokes every client session (emergency control). Returns the count. */
    suspend fun revokeAllSessions(): Int {
        val now = clock()
        val count = try {
            store.revokeAllClientSessions(now)
        } catch (_: Exception) {
            return 0
        }
        audit("sessions_revoked_all", "count=$count")
        return count
    }

    /** Active client sessions, newest first, for the sessions UIs. */
    suspend fun listActiveSessions(): List<ClientSession> {
        val now = clock()
        return try {
            store.listClientSessions().filter { it.isActive(now) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ------------------------------------------------------------------
    // Password + TOTP login (Phase 5, remote path)
    // ------------------------------------------------------------------

    /** Login security state for the phone app's Security card. */
    suspend fun getLoginSecurityState(): LoginSecurityState {
        val creds = try {
            store.getSecurityCredentials()
        } catch (_: Exception) {
            null
        } ?: SecurityCredentials.EMPTY
        val totpUsable = creds.totpEnabled &&
            creds.totpSecretCiphertext?.let { secretProtector.unprotect(it) } != null
        val remaining = try {
            store.countUnusedBackupCodes()
        } catch (_: Exception) {
            0
        }
        return LoginSecurityState(
            passwordSet = creds.passwordHash != null,
            totpEnabled = creds.totpEnabled,
            totpUsable = totpUsable,
            backupCodesRemaining = remaining,
            lastLoginAt = creds.lastLoginAt,
            lastLoginIp = creds.lastLoginIp,
        )
    }

    /**
     * Sets the login password for the first time (app only). Returns
     * [PasswordChangeResult.AlreadySet] when a password exists — use
     * [changePassword] then. Only the hash is stored.
     */
    suspend fun setPassword(newPassword: String): PasswordChangeResult {
        val strength = PasswordHasher.evaluate(newPassword)
        if (!strength.meetsMinimum) return PasswordChangeResult.TooWeak(strength)
        // Hash outside the mutex: PBKDF2 takes ~100–300 ms and must not
        // block pairing/login while it runs.
        val hash = PasswordHasher.hash(newPassword)
        val now = clock()
        mutex.withLock {
            val creds = readCredentials()
            if (creds.passwordHash != null) return PasswordChangeResult.AlreadySet
            try {
                store.saveSecurityCredentials(
                    creds.copy(passwordHash = hash, passwordChangedAt = now),
                )
            } catch (_: Exception) {
                return PasswordChangeResult.TooWeak(strength)
            }
            audit("password_set", null)
            return PasswordChangeResult.Ok
        }
    }

    /**
     * Changes the login password (app only). Requires the current
     * password. A change revokes every session — a password change is
     * a security event, and sessions issued under the old password
     * must not survive it.
     */
    suspend fun changePassword(
        currentPassword: String,
        newPassword: String,
    ): PasswordChangeResult {
        val strength = PasswordHasher.evaluate(newPassword)
        if (!strength.meetsMinimum) return PasswordChangeResult.TooWeak(strength)
        val newHash = PasswordHasher.hash(newPassword)
        val now = clock()
        mutex.withLock {
            val creds = readCredentials()
            val current = creds.passwordHash
                ?: return PasswordChangeResult.NoPasswordSet
            if (!PasswordHasher.verify(currentPassword, current)) {
                return PasswordChangeResult.WrongCurrentPassword
            }
            try {
                store.saveSecurityCredentials(
                    creds.copy(passwordHash = newHash, passwordChangedAt = now),
                )
            } catch (_: Exception) {
                return PasswordChangeResult.TooWeak(strength)
            }
            val revoked = try {
                store.revokeAllClientSessions(now)
            } catch (_: Exception) {
                0
            }
            audit("password_changed", "sessions_revoked=$revoked")
            return PasswordChangeResult.Ok
        }
    }

    /**
     * Starts TOTP enrollment (app only): generates a fresh secret and
     * returns the QR payload + manual code for the authenticator app.
     * Returns null when no password is set yet (set one first) or when
     * 2FA is already enabled (reset it first). The secret stays
     * in-memory until [confirmTotpEnrollment] proves the user can
     * produce a valid code.
     */
    suspend fun beginTotpEnrollment(): TotpEnrollment? {
        mutex.withLock {
            val creds = readCredentials()
            if (creds.passwordHash == null) return null
            if (creds.totpEnabled) return null
            val secret = Totp.generateSecret()
            pendingTotpSecret = secret
            return TotpEnrollment(
                otpauthUri = Totp.otpauthUri(secret),
                manualCode = Totp.base32Encode(secret),
            )
        }
    }

    /** Abandons an enrollment in progress (the secret is discarded). */
    suspend fun cancelTotpEnrollment() {
        mutex.withLock { pendingTotpSecret = null }
    }

    /**
     * Confirms TOTP enrollment with a code from the authenticator app.
     * On success 2FA is enabled, the secret is stored encrypted, and
     * ten backup codes are generated — returned here, shown to the
     * user once, and never retrievable again.
     */
    suspend fun confirmTotpEnrollment(code: String): TotpConfirmResult {
        val now = clock()
        mutex.withLock {
            val secret = pendingTotpSecret
                ?: return TotpConfirmResult.NoEnrollmentInProgress
            if (!Totp.verify(secret, code.trim(), now)) {
                return TotpConfirmResult.InvalidCode
            }
            val ciphertext = try {
                secretProtector.protect(secret)
            } catch (_: Exception) {
                return TotpConfirmResult.InvalidCode
            }
            pendingTotpSecret = null
            val creds = readCredentials()
            try {
                store.saveSecurityCredentials(
                    creds.copy(
                        totpSecretCiphertext = ciphertext,
                        totpEnabled = true,
                        totpEnabledAt = now,
                    ),
                )
            } catch (_: Exception) {
                return TotpConfirmResult.InvalidCode
            }
            val codes = BackupCodes.generate()
            try {
                store.clearBackupCodes()
                store.addBackupCodes(codes.map { BackupCodes.hashCode(it) }, now)
            } catch (_: Exception) {
                // 2FA is on but the backup codes did not persist: the
                // owner can regenerate them from the app. Do not fail
                // the enrollment for it.
                audit("totp_enabled", "backup_codes=0 storage_failed=true")
                return TotpConfirmResult.Enabled(emptyList())
            }
            audit("totp_enabled", "backup_codes=${codes.size}")
            return TotpConfirmResult.Enabled(codes)
        }
    }

    /**
     * Generates a fresh set of backup codes (app only), invalidating
     * the old set. Requires the login password. Returns null when the
     * password is wrong, no password is set, or 2FA is off.
     */
    suspend fun regenerateBackupCodes(password: String): List<String>? {
        val now = clock()
        mutex.withLock {
            val creds = readCredentials()
            val hash = creds.passwordHash ?: return null
            if (!creds.totpEnabled) return null
            if (!PasswordHasher.verify(password, hash)) return null
            val codes = BackupCodes.generate()
            try {
                store.clearBackupCodes()
                store.addBackupCodes(codes.map { BackupCodes.hashCode(it) }, now)
            } catch (_: Exception) {
                return null
            }
            audit("backup_codes_regenerated", "count=${codes.size}")
            return codes
        }
    }

    /**
     * Turns 2FA off (app only). Requires the login password — this is
     * the only way to reset 2FA; there is deliberately no browser
     * endpoint for it. Revokes every session: a 2FA reset is a
     * security event like a password change.
     */
    suspend fun resetTotp(password: String): Boolean {
        val now = clock()
        mutex.withLock {
            val creds = readCredentials()
            val hash = creds.passwordHash ?: return false
            if (!PasswordHasher.verify(password, hash)) return false
            pendingTotpSecret = null
            try {
                store.saveSecurityCredentials(
                    creds.copy(
                        totpSecretCiphertext = null,
                        totpEnabled = false,
                        totpEnabledAt = null,
                    ),
                )
                store.clearBackupCodes()
            } catch (_: Exception) {
                return false
            }
            val revoked = try {
                store.revokeAllClientSessions(now)
            } catch (_: Exception) {
                0
            }
            audit("totp_reset", "sessions_revoked=$revoked")
            return true
        }
    }

    /**
     * Password login (browser side, POST /auth/login). No phone
     * approval is needed — the password plus the second factor IS the
     * approval.
     *
     * The result never distinguishes a wrong password from a wrong
     * second factor: both are [LoginResult.InvalidLogin]. The audit
     * log (phone only) records which half failed, for the owner's eyes.
     *
     * Rate limiting is per-IP AND per-account: 5 failures from one IP
     * locks that IP out for 15 minutes, and 5 failures in total lock
     * the account for 15 minutes. The per-account lockout is a
     * deliberate trade-off (an attacker can trigger a 15-minute
     * lockout, but cannot get in); pairing — which needs the phone
     * anyway — is unaffected and always remains as the owner's way in.
     */
    suspend fun login(
        password: String,
        totpCode: String?,
        clientLabel: String,
        remoteHost: String,
    ): LoginResult {
        val now = clock()
        mutex.withLock {
            val lockedUntil = loginLockedUntil(remoteHost, now)
            if (lockedUntil > now) {
                return LoginResult.RateLimited((lockedUntil - now) / 1000)
            }
            val creds = try {
                store.getSecurityCredentials()
            } catch (_: Exception) {
                null
            } ?: SecurityCredentials.EMPTY
            val hash = creds.passwordHash
            if (hash == null) {
                audit("login_failed", "reason=password_not_set host=$remoteHost")
                return LoginResult.PasswordNotSet
            }
            if (!PasswordHasher.verify(password, hash)) {
                recordLoginFailure(remoteHost, now)
                audit("login_failed", "reason=password host=$remoteHost")
                return LoginResult.InvalidLogin
            }
            // Password is right. Second factor next, when 2FA is on.
            var usedBackupCode = false
            var backupCodesRemaining: Int? = null
            if (creds.totpEnabled) {
                val secret = creds.totpSecretCiphertext
                    ?.let { secretProtector.unprotect(it) }
                if (secret == null) {
                    // 2FA is on but the secret cannot be decrypted
                    // (Keystore key lost): fail closed. The owner
                    // resets 2FA from the app.
                    recordLoginFailure(remoteHost, now)
                    audit("login_failed", "reason=totp_unavailable host=$remoteHost")
                    return LoginResult.InvalidLogin
                }
                val code = totpCode?.trim().orEmpty()
                if (code.isNotEmpty() && Totp.verify(secret, code, now)) {
                    backupCodesRemaining = countBackupCodes()
                } else if (code.isNotEmpty() && consumeBackupCode(code, now)) {
                    usedBackupCode = true
                    backupCodesRemaining = countBackupCodes()
                } else {
                    recordLoginFailure(remoteHost, now)
                    audit("login_failed", "reason=second_factor host=$remoteHost")
                    return LoginResult.InvalidLogin
                }
            }
            // Success: clear the failure counters, issue the session,
            // and record the login for the Security card.
            loginFailures.remove(remoteHost)
            accountLoginFailures = FailureWindow(count = 0, windowStart = 0, lockedUntil = 0)
            val issued = try {
                createSession(
                    clientLabel = clientLabel,
                    remoteHost = remoteHost,
                    createdVia = if (usedBackupCode) {
                        CREATED_VIA_BACKUP_CODE
                    } else {
                        CREATED_VIA_LOGIN
                    },
                    now = now,
                )
            } catch (_: Exception) {
                // The session must be durable before the token is
                // handed out; if the write fails, the login fails
                // (the backup code, if one was used, stays spent —
                // single-use by design).
                return LoginResult.InvalidLogin
            }
            try {
                store.saveSecurityCredentials(
                    creds.copy(lastLoginAt = now, lastLoginIp = remoteHost),
                )
            } catch (_: Exception) {
                // The session is already issued; a failed last-login
                // update must not invalidate it.
            }
            val secondFactor = when {
                usedBackupCode -> "backup_code"
                creds.totpEnabled -> "totp"
                else -> "none"
            }
            audit(
                "login_success",
                "client=$clientLabel host=$remoteHost second_factor=$secondFactor",
            )
            return LoginResult.Success(
                token = issued.second,
                expiresAt = issued.first.expiresAt,
                backupCodesRemaining = backupCodesRemaining,
                usedBackupCode = usedBackupCode,
            )
        }
    }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    /** One failed pairing attempt from [remoteHost]; locks out at 5. */
    private suspend fun recordFailure(remoteHost: String, now: Long) {
        val window = failures.getOrPut(remoteHost) {
            FailureWindow(count = 0, windowStart = now, lockedUntil = 0)
        }
        if (now - window.windowStart > LOCKOUT_MILLIS) {
            window.count = 0
            window.windowStart = now
            window.lockedUntil = 0
        }
        window.count += 1
        if (window.count >= MAX_FAILED_ATTEMPTS) {
            window.lockedUntil = now + LOCKOUT_MILLIS
            audit(
                "rate_limit_lockout",
                "host=$remoteHost attempts=${window.count}",
            )
        }
    }

    /**
     * One failed login attempt: counted per-IP AND per-account. Either
     * counter reaching [MAX_FAILED_ATTEMPTS] locks its scope out for
     * [LOCKOUT_MILLIS].
     */
    private suspend fun recordLoginFailure(remoteHost: String, now: Long) {
        val window = loginFailures.getOrPut(remoteHost) {
            FailureWindow(count = 0, windowStart = now, lockedUntil = 0)
        }
        if (now - window.windowStart > LOCKOUT_MILLIS) {
            window.count = 0
            window.windowStart = now
            window.lockedUntil = 0
        }
        window.count += 1
        if (window.count >= MAX_FAILED_ATTEMPTS && window.lockedUntil <= now) {
            window.lockedUntil = now + LOCKOUT_MILLIS
            audit(
                "login_lockout",
                "scope=ip host=$remoteHost attempts=${window.count}",
            )
        }
        val account = accountLoginFailures
        if (now - account.windowStart > LOCKOUT_MILLIS) {
            account.count = 0
            account.windowStart = now
            account.lockedUntil = 0
        }
        account.count += 1
        if (account.count >= MAX_FAILED_ATTEMPTS && account.lockedUntil <= now) {
            account.lockedUntil = now + LOCKOUT_MILLIS
            audit(
                "login_lockout",
                "scope=account attempts=${account.count}",
            )
        }
    }

    /** Epoch millis until which login is locked for [remoteHost]
     *  (per-IP or per-account, whichever is later); 0 when unlocked. */
    private fun loginLockedUntil(remoteHost: String, now: Long): Long {
        val ipLocked = loginFailures[remoteHost]?.lockedUntil ?: 0
        val accountLocked = accountLoginFailures.lockedUntil
        val lockedUntil = maxOf(ipLocked, accountLocked)
        return if (lockedUntil > now) lockedUntil else 0
    }

    /**
     * Creates a session row and returns (session, raw token). The row
     * must be durable before the token is handed out — callers treat a
     * throw here as a failed login/pairing.
     */
    private suspend fun createSession(
        clientLabel: String,
        remoteHost: String,
        createdVia: String,
        now: Long,
    ): Pair<ClientSession, String> {
        val token = generateToken()
        val session = ClientSession(
            tokenHash = hashToken(token),
            clientLabel = clientLabel,
            createdAt = now,
            expiresAt = now + SESSION_TTL_MILLIS,
            lastSeenAt = now,
            createdFromIp = remoteHost.takeIf { it.isNotBlank() },
            createdVia = createdVia,
        )
        val id = store.createClientSession(session)
        return session.copy(id = id) to token
    }

    /** Credentials row, or EMPTY when nothing is stored / the read fails. */
    private suspend fun readCredentials(): SecurityCredentials {
        return try {
            store.getSecurityCredentials()
        } catch (_: Exception) {
            null
        } ?: SecurityCredentials.EMPTY
    }

    /** Unused backup codes, or 0 when the count cannot be read. */
    private suspend fun countBackupCodes(): Int {
        return try {
            store.countUnusedBackupCodes()
        } catch (_: Exception) {
            0
        }
    }

    /** Spends a backup code; false when unknown or already used. */
    private suspend fun consumeBackupCode(code: String, now: Long): Boolean {
        return try {
            store.consumeBackupCode(BackupCodes.hashCode(code), now)
        } catch (_: Exception) {
            false
        }
    }

    /** Drops expired codes and terminal/expired pairing requests. */
    private fun pruneExpired(now: Long) {
        codes.entries.removeIf { it.value.expiresAt <= now }
        var changed = false
        val iterator = pending.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val request = entry.value
            if (request.expiresAt <= now) {
                iterator.remove()
                changed = true
            }
        }
        if (changed) refreshPendingFlow()
    }

    private fun refreshPendingFlow() {
        _pendingPairings.value = pending.values
            .filter { it.state == PairingState.AWAITING_APPROVAL }
            .sortedBy { it.requestedAt }
    }

    private suspend fun audit(event: String, detail: String?) {
        try {
            store.insertAudit(event, detail, clock())
        } catch (_: Exception) {
            // Audit logging must never break the operation it records.
        }
    }

    private fun generateToken(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return TOKEN_PREFIX + java.util.Base64.getUrlEncoder()
            .withoutPadding().encodeToString(bytes)
    }

    private fun randomId(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** First 8 chars of an id — enough to correlate audit lines, useless as a secret. */
    private fun shortId(id: String): String = id.take(8)
}
