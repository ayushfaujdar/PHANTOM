package com.phantom.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for [ViewTokenService]: short-lived tokens bound to a
 * single resource, used by <img>/<video>/<iframe>/anchor downloads that
 * cannot send an Authorization header.
 */
class ViewTokenServiceTest {

    private class FakeClock(var now: Long = 1_700_000_000_000L) {
        fun advance(millis: Long) {
            now += millis
        }
    }

    @Test
    fun `created token validates for its resource`() {
        val clock = FakeClock()
        val service = ViewTokenService(clock = { clock.now })
        val (token, expiresAt) = service.create("media:123")
        assertTrue(token.startsWith(ViewTokenService.TOKEN_PREFIX))
        assertEquals(clock.now + ViewTokenService.DEFAULT_TTL_MILLIS, expiresAt)
        assertTrue(service.validate(token, "media:123"))
    }

    @Test
    fun `token does not validate for another resource`() {
        val clock = FakeClock()
        val service = ViewTokenService(clock = { clock.now })
        val (token, _) = service.create("media:123")
        assertFalse(service.validate(token, "media:124"))
        assertFalse(service.validate(token, "file:1:a.pdf"))
    }

    @Test
    fun `unknown token does not validate`() {
        val clock = FakeClock()
        val service = ViewTokenService(clock = { clock.now })
        assertFalse(service.validate("vt_notsuchtoken", "media:123"))
        assertFalse(service.validate("not-a-view-token", "media:123"))
        assertFalse(service.validate("", "media:123"))
    }

    @Test
    fun `expired token does not validate`() {
        val clock = FakeClock()
        val service = ViewTokenService(clock = { clock.now })
        val (token, _) = service.create("media:123")
        clock.advance(ViewTokenService.DEFAULT_TTL_MILLIS - 1_000)
        assertTrue(service.validate(token, "media:123"))
        clock.advance(2_000)
        assertFalse(service.validate(token, "media:123"))
    }

    @Test
    fun `token is multi-use within its lifetime`() {
        val clock = FakeClock()
        val service = ViewTokenService(clock = { clock.now })
        val (token, _) = service.create("media:123")
        repeat(5) {
            assertTrue(service.validate(token, "media:123"))
        }
    }

    @Test
    fun `two tokens for the same resource are independent`() {
        val clock = FakeClock()
        val service = ViewTokenService(clock = { clock.now })
        val (first, _) = service.create("media:123")
        val (second, _) = service.create("media:123")
        assertTrue(first != second)
        assertTrue(service.validate(first, "media:123"))
        assertTrue(service.validate(second, "media:123"))
    }

    @Test
    fun `resource keys are built as expected`() {
        assertEquals("media:42", ViewTokenService.mediaResource(42))
        assertEquals("file:1:Docs/a.pdf", ViewTokenService.fileResource(1, "Docs/a.pdf"))
    }
}
