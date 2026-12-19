package com.phantom.auth

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for [AuthService] — pairing codes, tokens, sessions,
 * expiry and rate limiting — with an in-memory store and a fake clock,
 * so time can be moved forward without waiting.
 */
class AuthServiceTest {

    private class FakeClock(var now: Long = 1_700_000_000_000L) {
        fun advance(millis: Long) {
            now += millis
        }
    }

    private class Fixture {
        val clock = FakeClock()
        val store = InMemoryAuthStore()
        val auth = AuthService(store, TestSecretProtector()) { clock.now }
    }

    /** Runs the full happy path and returns the issued session token. */
    private suspend fun pairAndApprove(
        fixture: Fixture,
        clientLabel: String = "Test Browser",
    ): String {
        val code = fixture.auth.createPairingCode()
        val pending = fixture.auth.requestPairing(code.code, clientLabel, "127.0.0.1")
        assertTrue(pending is PairRequestResult.Pending)
        val pairingId = (pending as PairRequestResult.Pending).pairingId
        assertTrue(fixture.auth.approvePairing(pairingId))
        val status = fixture.auth.pairingStatus(pairingId)
        assertTrue(status is PairingStatusResult.Status)
        val token = (status as PairingStatusResult.Status).token
        assertNotNull(token)
        return token!!
    }

    @Test
    fun `pairing codes are six digits and unique`() = runBlocking {
        val f = Fixture()
        val first = f.auth.createPairingCode()
        val second = f.auth.createPairingCode()
        assertTrue(first.code.matches(Regex("\\d{6}")))
        assertTrue(second.code.matches(Regex("\\d{6}")))
        assertNotEquals(first.code, second.code)
        assertNotEquals(first.pairingId, second.pairingId)
        assertEquals(f.clock.now + AuthService.PAIRING_CODE_TTL_MILLIS, first.expiresAt)
    }

    @Test
    fun `pairing code is single-use`() = runBlocking {
        val f = Fixture()
        val code = f.auth.createPairingCode()
        val first = f.auth.requestPairing(code.code, "Browser", "127.0.0.1")
        assertTrue(first is PairRequestResult.Pending)
        val second = f.auth.requestPairing(code.code, "Browser", "127.0.0.1")
        assertTrue(second is PairRequestResult.Rejected)
        assertEquals(
            "invalid_code",
            (second as PairRequestResult.Rejected).reason,
        )
    }

    @Test
    fun `pairing code expires`() = runBlocking {
        val f = Fixture()
        val code = f.auth.createPairingCode()
        f.clock.advance(AuthService.PAIRING_CODE_TTL_MILLIS + 1_000)
        val result = f.auth.requestPairing(code.code, "Browser", "127.0.0.1")
        assertTrue(result is PairRequestResult.Rejected)
        assertEquals(
            "expired_code",
            (result as PairRequestResult.Rejected).reason,
        )
    }

    @Test
    fun `approve issues a token that validates`() = runBlocking {
        val f = Fixture()
        val token = pairAndApprove(f, "Chrome · Windows")
        assertTrue(token.startsWith(AuthService.TOKEN_PREFIX))
        val session = f.auth.validateToken(token)
        assertNotNull(session)
        assertEquals("Chrome · Windows", session!!.clientLabel)
        assertEquals(f.clock.now + AuthService.SESSION_TTL_MILLIS, session.expiresAt)
    }

    @Test
    fun `tokens are stored hashed never raw`() = runBlocking {
        val f = Fixture()
        val token = pairAndApprove(f)
        assertNull(f.store.findClientSessionByTokenHash(token))
        assertNotNull(
            f.store.findClientSessionByTokenHash(AuthService.hashToken(token)),
        )
    }

    @Test
    fun `deny yields no token`() = runBlocking {
        val f = Fixture()
        val code = f.auth.createPairingCode()
        val pending = f.auth.requestPairing(code.code, "Browser", "127.0.0.1")
        val pairingId = (pending as PairRequestResult.Pending).pairingId
        assertTrue(f.auth.denyPairing(pairingId))
        val status = f.auth.pairingStatus(pairingId)
        assertTrue(status is PairingStatusResult.Status)
        assertEquals(
            PairingState.DENIED,
            (status as PairingStatusResult.Status).state,
        )
        assertNull(status.token)
        // Denying twice is a no-op, not an error that issues anything.
        assertFalse(f.auth.denyPairing(pairingId))
        assertFalse(f.auth.approvePairing(pairingId))
    }

    @Test
    fun `pending pairing expires without a decision`() = runBlocking {
        val f = Fixture()
        val code = f.auth.createPairingCode()
        val pending = f.auth.requestPairing(code.code, "Browser", "127.0.0.1")
        val pairingId = (pending as PairRequestResult.Pending).pairingId
        f.clock.advance(AuthService.PAIRING_APPROVAL_TTL_MILLIS + 1_000)
        val status = f.auth.pairingStatus(pairingId)
        assertTrue(status is PairingStatusResult.Status)
        assertEquals(
            PairingState.EXPIRED,
            (status as PairingStatusResult.Status).state,
        )
        assertNull(status.token)
        assertFalse(f.auth.approvePairing(pairingId))
    }

    @Test
    fun `unknown tokens fail validation`() = runBlocking {
        val f = Fixture()
        assertNull(f.auth.validateToken("ph_thisisnotarealtoken"))
        assertNull(f.auth.validateToken("garbage"))
        assertNull(f.auth.validateToken(""))
    }

    @Test
    fun `session expires after 30 days`() = runBlocking {
        val f = Fixture()
        val token = pairAndApprove(f)
        assertNotNull(f.auth.validateToken(token))
        f.clock.advance(AuthService.SESSION_TTL_MILLIS + 1_000)
        assertNull(f.auth.validateToken(token))
    }

    @Test
    fun `revokeSession invalidates the token`() = runBlocking {
        val f = Fixture()
        val token = pairAndApprove(f)
        val session = f.auth.validateToken(token)!!
        f.auth.revokeSession(session.id)
        assertNull(f.auth.validateToken(token))
        assertTrue(f.store.auditEvents().contains("session_revoked"))
    }

    @Test
    fun `revokeAllSessions invalidates every token`() = runBlocking {
        val f = Fixture()
        val first = pairAndApprove(f, "Browser A")
        val second = pairAndApprove(f, "Browser B")
        assertEquals(2, f.auth.revokeAllSessions())
        assertNull(f.auth.validateToken(first))
        assertNull(f.auth.validateToken(second))
        assertTrue(f.store.auditEvents().contains("sessions_revoked_all"))
        // Revoking again finds nothing left to revoke.
        assertEquals(0, f.auth.revokeAllSessions())
    }

    @Test
    fun `listActiveSessions excludes revoked and expired`() = runBlocking {
        val f = Fixture()
        val kept = pairAndApprove(f, "Kept")
        val revoked = pairAndApprove(f, "Revoked")
        val revokedSession = f.auth.validateToken(revoked)!!
        f.auth.revokeSession(revokedSession.id)
        val labels = f.auth.listActiveSessions().map { it.clientLabel }
        assertEquals(listOf("Kept"), labels)
        assertNotNull(f.auth.validateToken(kept))
        f.clock.advance(AuthService.SESSION_TTL_MILLIS + 1_000)
        assertTrue(f.auth.listActiveSessions().isEmpty())
    }

    @Test
    fun `rate limiting locks out after five failures`() = runBlocking {
        val f = Fixture()
        repeat(5) {
            val result = f.auth.requestPairing("000000", "Browser", "203.0.113.7")
            assertTrue(result is PairRequestResult.Rejected)
        }
        val locked = f.auth.requestPairing("000000", "Browser", "203.0.113.7")
        assertTrue(locked is PairRequestResult.RateLimited)
        assertTrue((locked as PairRequestResult.RateLimited).retryAfterSeconds > 0)
        assertTrue(f.store.auditEvents().contains("rate_limit_lockout"))
        // A different host is unaffected.
        val other = f.auth.requestPairing("000000", "Browser", "198.51.100.9")
        assertTrue(other is PairRequestResult.Rejected)
        // The lockout lifts after the lockout window.
        f.clock.advance(AuthService.LOCKOUT_MILLIS + 1_000)
        val after = f.auth.requestPairing("000000", "Browser", "203.0.113.7")
        assertTrue(after is PairRequestResult.Rejected)
    }

    @Test
    fun `successful pairing resets the failure counter`() = runBlocking {
        val f = Fixture()
        repeat(4) {
            f.auth.requestPairing("000000", "Browser", "203.0.113.7")
        }
        val code = f.auth.createPairingCode()
        val ok = f.auth.requestPairing(code.code, "Browser", "203.0.113.7")
        assertTrue(ok is PairRequestResult.Pending)
        // Four more failures after the success: still rejected, not locked.
        repeat(4) {
            val result = f.auth.requestPairing("000000", "Browser", "203.0.113.7")
            assertTrue(result is PairRequestResult.Rejected)
        }
    }

    @Test
    fun `cancelPairingCode invalidates the code`() = runBlocking {
        val f = Fixture()
        val code = f.auth.createPairingCode()
        f.auth.cancelPairingCode(code.pairingId)
        val result = f.auth.requestPairing(code.code, "Browser", "127.0.0.1")
        assertTrue(result is PairRequestResult.Rejected)
    }

    @Test
    fun `auth events are audit-logged`() = runBlocking {
        val f = Fixture()
        pairAndApprove(f)
        val events = f.store.auditEvents()
        assertTrue(events.contains("pairing_requested"))
        assertTrue(events.contains("pairing_approved"))
    }
}
