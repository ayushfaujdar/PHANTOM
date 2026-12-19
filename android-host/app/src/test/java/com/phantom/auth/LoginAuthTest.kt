package com.phantom.auth

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the Phase 5 password + TOTP login in [AuthService]:
 * password setup/change, TOTP enrollment, login success/failure,
 * backup codes, rate limiting, and the no-enumeration error behavior.
 * Uses the in-memory store, a test secret protector and a fake clock.
 */
class LoginAuthTest {

    private class FakeClock(var now: Long = 1_700_000_000_000L) {
        fun advance(millis: Long) {
            now += millis
        }
    }

    private class Fixture {
        val clock = FakeClock()
        val store = InMemoryAuthStore()
        val auth = AuthService(store, TestSecretProtector()) { clock.now }

        suspend fun setPassword(password: String = PASSWORD) {
            val result = auth.setPassword(password)
            assertTrue(result is PasswordChangeResult.Ok)
        }

        /** Enables 2FA and returns the backup codes. */
        suspend fun enableTotp(): List<String> {
            val enrollment = auth.beginTotpEnrollment()
            assertNotNull(enrollment)
            val secret = Totp.base32Decode(enrollment!!.manualCode)!!
            val code = Totp.code(secret, clock.now)
            val result = auth.confirmTotpEnrollment(code)
            assertTrue(result is TotpConfirmResult.Enabled)
            return (result as TotpConfirmResult.Enabled).backupCodes
        }

        /** A valid TOTP code for the enrolled secret at the fake clock. */
        fun currentTotpCode(enrollment: TotpEnrollment): String {
            val secret = Totp.base32Decode(enrollment.manualCode)!!
            return Totp.code(secret, clock.now)
        }
    }

    companion object {
        private const val PASSWORD = "correct horse battery staple"
        private const val HOST = "203.0.113.7"
    }

    // --- Password setup ---

    @Test
    fun `login before any password is set returns password not set`() = runBlocking {
        val f = Fixture()
        val result = f.auth.login(PASSWORD, null, "Browser", HOST)
        assertTrue(result is LoginResult.PasswordNotSet)
        assertTrue(f.store.auditEvents().contains("login_failed"))
    }

    @Test
    fun `weak password is rejected on setup`() = runBlocking {
        val f = Fixture()
        val result = f.auth.setPassword("short")
        assertTrue(result is PasswordChangeResult.TooWeak)
        assertFalse(f.auth.getLoginSecurityState().passwordSet)
    }

    @Test
    fun `set password stores a hash never the plaintext`() = runBlocking {
        val f = Fixture()
        f.setPassword()
        val stored = f.store.getSecurityCredentials()!!
        assertNotNull(stored.passwordHash)
        assertFalse(stored.passwordHash!!.contains(PASSWORD))
        assertTrue(stored.passwordHash!!.startsWith("pbkdf2-sha256\$"))
        assertTrue(f.auth.getLoginSecurityState().passwordSet)
    }

    @Test
    fun `second setup is rejected use change instead`() = runBlocking {
        val f = Fixture()
        f.setPassword()
        val result = f.auth.setPassword("another long password 99")
        assertTrue(result is PasswordChangeResult.AlreadySet)
    }

    // --- Password login without 2FA ---

    @Test
    fun `login with the right password issues a token that validates`() = runBlocking {
        val f = Fixture()
        f.setPassword()
        val result = f.auth.login(PASSWORD, null, "Chrome · macOS", HOST)
        assertTrue(result is LoginResult.Success)
        val success = result as LoginResult.Success
        assertTrue(success.token.startsWith(AuthService.TOKEN_PREFIX))
        assertFalse(success.usedBackupCode)
        assertNull(success.backupCodesRemaining)
        val session = f.auth.validateToken(success.token)
        assertNotNull(session)
        assertEquals("Chrome · macOS", session!!.clientLabel)
        assertEquals(HOST, session.createdFromIp)
        assertEquals(AuthService.CREATED_VIA_LOGIN, session.createdVia)
        assertTrue(f.store.auditEvents().contains("login_success"))
        // Last-login info is recorded for the Security card.
        val state = f.auth.getLoginSecurityState()
        assertEquals(f.clock.now, state.lastLoginAt)
        assertEquals(HOST, state.lastLoginIp)
    }

    @Test
    fun `wrong password and wrong second factor are indistinguishable`() = runBlocking {
        val f = Fixture()
        f.setPassword()
        val enrollment = f.auth.beginTotpEnrollment()!!
        f.auth.confirmTotpEnrollment(f.currentTotpCode(enrollment))
        val wrongPassword = f.auth.login("wrong password here!", "123456", "B", HOST)
        val wrongCode = f.auth.login(PASSWORD, "000000", "B", HOST)
        val missingCode = f.auth.login(PASSWORD, null, "B", HOST)
        // The exact same result object for every failure mode.
        assertEquals(LoginResult.InvalidLogin, wrongPassword)
        assertEquals(LoginResult.InvalidLogin, wrongCode)
        assertEquals(LoginResult.InvalidLogin, missingCode)
    }

    // --- Rate limiting ---

    @Test
    fun `five failed logins lock out the account`() = runBlocking {
        val f = Fixture()
        f.setPassword()
        repeat(5) {
            val result = f.auth.login("wrong password here!", null, "B", HOST)
            assertTrue(result is LoginResult.InvalidLogin)
        }
        val locked = f.auth.login(PASSWORD, null, "B", HOST)
        assertTrue(locked is LoginResult.RateLimited)
        assertTrue((locked as LoginResult.RateLimited).retryAfterSeconds > 0)
        // The per-account lockout blocks other hosts too.
        val otherHost = f.auth.login(PASSWORD, null, "B", "198.51.100.9")
        assertTrue(otherHost is LoginResult.RateLimited)
        assertTrue(f.store.auditEvents().contains("login_lockout"))
        // The lockout lifts after the window.
        f.clock.advance(AuthService.LOCKOUT_MILLIS + 1_000)
        val after = f.auth.login(PASSWORD, null, "B", HOST)
        assertTrue(after is LoginResult.Success)
    }

    @Test
    fun `successful login resets the failure counters`() = runBlocking {
        val f = Fixture()
        f.setPassword()
        repeat(4) {
            f.auth.login("wrong password here!", null, "B", HOST)
        }
        val ok = f.auth.login(PASSWORD, null, "B", HOST)
        assertTrue(ok is LoginResult.Success)
        // Four more failures after the success: still rejected, not locked.
        repeat(4) {
            val result = f.auth.login("wrong password here!", null, "B", HOST)
            assertTrue(result is LoginResult.InvalidLogin)
        }
    }

    @Test
    fun `pairing failures do not lock login and vice versa`() = runBlocking {
        val f = Fixture()
        f.setPassword()
        repeat(4) {
            f.auth.requestPairing("000000", "B", HOST)
        }
        // Login still works after pairing failures.
        assertTrue(f.auth.login(PASSWORD, null, "B", HOST) is LoginResult.Success)
        repeat(4) {
            f.auth.login("wrong password here!", null, "B", HOST)
        }
        // Pairing still works after login failures.
        val code = f.auth.createPairingCode()
        val pair = f.auth.requestPairing(code.code, "B", HOST)
        assertTrue(pair is PairRequestResult.Pending)
    }

    // --- Password change ---

    @Test
    fun `change password needs the current password and revokes sessions`() = runBlocking {
        val f = Fixture()
        f.setPassword()
        val login = f.auth.login(PASSWORD, null, "B", HOST) as LoginResult.Success
        assertNotNull(f.auth.validateToken(login.token))

        val wrong = f.auth.changePassword("not the password!!", "new long password 42")
        assertTrue(wrong is PasswordChangeResult.WrongCurrentPassword)
        val weak = f.auth.changePassword(PASSWORD, "short")
        assertTrue(weak is PasswordChangeResult.TooWeak)

        val changed = f.auth.changePassword(PASSWORD, "new long password 42")
        assertTrue(changed is PasswordChangeResult.Ok)
        // Old password is dead; the old session is revoked.
        assertTrue(f.auth.login(PASSWORD, null, "B", HOST) is LoginResult.InvalidLogin)
        assertNull(f.auth.validateToken(login.token))
        assertTrue(f.auth.login("new long password 42", null, "B", HOST) is LoginResult.Success)
        assertTrue(f.store.auditEvents().contains("password_changed"))
    }

    @Test
    fun `change before setup reports no password set`() = runBlocking {
        val f = Fixture()
        val result = f.auth.changePassword("anything at all 1", "new long password 42")
        assertTrue(result is PasswordChangeResult.NoPasswordSet)
    }

    // --- TOTP enrollment ---

    @Test
    fun `enrollment needs a password first`() = runBlocking {
        val f = Fixture()
        assertNull(f.auth.beginTotpEnrollment())
    }

    @Test
    fun `enrollment confirm requires a valid code`() = runBlocking {
        val f = Fixture()
        f.setPassword()
        val enrollment = f.auth.beginTotpEnrollment()
        assertNotNull(enrollment)
        assertTrue(enrollment!!.otpauthUri.startsWith("otpauth://totp/"))
        assertTrue(enrollment.manualCode.matches(Regex("[A-Z2-7=]+")))

        val wrong = f.auth.confirmTotpEnrollment("000000")
        assertTrue(wrong is TotpConfirmResult.InvalidCode)
        assertFalse(f.auth.getLoginSecurityState().totpEnabled)

        val codes = f.enableTotp()
        assertEquals(BackupCodes.COUNT, codes.size)
        val state = f.auth.getLoginSecurityState()
        assertTrue(state.totpEnabled)
        assertTrue(state.totpUsable)
        assertEquals(BackupCodes.COUNT, state.backupCodesRemaining)
        assertTrue(f.store.auditEvents().contains("totp_enabled"))
    }

    @Test
    fun `confirm without enrollment reports none in progress`() = runBlocking {
        val f = Fixture()
        f.setPassword()
        val result = f.auth.confirmTotpEnrollment("123456")
        assertTrue(result is TotpConfirmResult.NoEnrollmentInProgress)
    }

    @Test
    fun `second enrollment is refused while 2fa is on`() = runBlocking {
        val f = Fixture()
        f.setPassword()
        f.enableTotp()
        assertNull(f.auth.beginTotpEnrollment())
    }

    // --- TOTP login ---

    @Test
    fun `login with password and totp succeeds`() = runBlocking {
        val f = Fixture()
        f.setPassword()
        val enrollment = f.auth.beginTotpEnrollment()!!
        f.auth.confirmTotpEnrollment(f.currentTotpCode(enrollment))
        val code = f.currentTotpCode(enrollment)
        val result = f.auth.login(PASSWORD, code, "B", HOST)
        assertTrue(result is LoginResult.Success)
        val success = result as LoginResult.Success
        assertFalse(success.usedBackupCode)
        assertEquals(BackupCodes.COUNT, success.backupCodesRemaining)
    }

    @Test
    fun `login accepts a totp code from the previous step`() = runBlocking {
        val f = Fixture()
        f.setPassword()
        val enrollment = f.auth.beginTotpEnrollment()!!
        f.auth.confirmTotpEnrollment(f.currentTotpCode(enrollment))
        val secret = Totp.base32Decode(enrollment.manualCode)!!
        val previousStep = Totp.code(secret, f.clock.now - Totp.PERIOD_MILLIS)
        val result = f.auth.login(PASSWORD, previousStep, "B", HOST)
        assertTrue(result is LoginResult.Success)
    }

    // --- Backup codes ---

    @Test
    fun `backup code login works once then the code is dead`() = runBlocking {
        val f = Fixture()
        f.setPassword()
        val codes = f.enableTotp()
        val first = codes.first()
        val result = f.auth.login(PASSWORD, first, "B", HOST)
        assertTrue(result is LoginResult.Success)
        val success = result as LoginResult.Success
        assertTrue(success.usedBackupCode)
        assertEquals(BackupCodes.COUNT - 1, success.backupCodesRemaining)
        val session = f.auth.validateToken(success.token)!!
        assertEquals(AuthService.CREATED_VIA_BACKUP_CODE, session.createdVia)
        // The same code is spent: it no longer logs in.
        val again = f.auth.login(PASSWORD, first, "B", HOST)
        assertTrue(again is LoginResult.InvalidLogin)
        assertEquals(
            BackupCodes.COUNT - 1,
            f.auth.getLoginSecurityState().backupCodesRemaining,
        )
    }

    @Test
    fun `backup codes accept dashes spaces and lowercase`() = runBlocking {
        val f = Fixture()
        f.setPassword()
        val codes = f.enableTotp()
        val typed = codes.first().lowercase().replace("-", " ")
        val result = f.auth.login(PASSWORD, typed, "B", HOST)
        assertTrue(result is LoginResult.Success)
    }

    @Test
    fun `regenerating backup codes invalidates the old set`() = runBlocking {
        val f = Fixture()
        f.setPassword()
        val old = f.enableTotp()
        assertNull(f.auth.regenerateBackupCodes("wrong password here!"))
        val fresh = f.auth.regenerateBackupCodes(PASSWORD)
        assertNotNull(fresh)
        assertEquals(BackupCodes.COUNT, fresh!!.size)
        assertTrue(f.auth.login(PASSWORD, old.first(), "B", HOST) is LoginResult.InvalidLogin)
        assertTrue(f.auth.login(PASSWORD, fresh.first(), "B", HOST) is LoginResult.Success)
        assertTrue(f.store.auditEvents().contains("backup_codes_regenerated"))
    }

    // --- 2FA reset ---

    @Test
    fun `reset totp needs the password and revokes sessions`() = runBlocking {
        val f = Fixture()
        f.setPassword()
        val enrollment = f.auth.beginTotpEnrollment()!!
        f.auth.confirmTotpEnrollment(f.currentTotpCode(enrollment))
        val login = f.auth.login(
            PASSWORD, f.currentTotpCode(enrollment), "B", HOST,
        ) as LoginResult.Success
        assertNotNull(f.auth.validateToken(login.token))

        assertFalse(f.auth.resetTotp("wrong password here!"))
        assertTrue(f.auth.getLoginSecurityState().totpEnabled)

        assertTrue(f.auth.resetTotp(PASSWORD))
        val state = f.auth.getLoginSecurityState()
        assertFalse(state.totpEnabled)
        assertEquals(0, state.backupCodesRemaining)
        assertNull(f.auth.validateToken(login.token))
        // Login works again with the password alone.
        assertTrue(f.auth.login(PASSWORD, null, "B", HOST) is LoginResult.Success)
        assertTrue(f.store.auditEvents().contains("totp_reset"))
    }
}
