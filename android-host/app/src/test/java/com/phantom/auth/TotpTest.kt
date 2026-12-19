package com.phantom.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for [Totp] (RFC 6238 / RFC 4226).
 *
 * The 6-digit vectors below are the RFC 6238 SHA-1 Appendix B values
 * reduced mod 10^6 (the RFC prints 8-digit codes; a 6-digit TOTP is
 * the same dynamic truncation mod 1,000,000). Secret is the ASCII
 * string "12345678901234567890".
 */
class TotpTest {

    private val secret = "12345678901234567890".toByteArray(Charsets.US_ASCII)

    @Test
    fun `rfc 6238 test vectors (6-digit)`() {
        // (epoch seconds, expected 6-digit code)
        val vectors = listOf(
            59L to "287082",
            1_111_111_109L to "081804",
            1_111_111_111L to "050471",
            1_234_567_890L to "005924",
            2_000_000_000L to "279037",
            20_000_000_000L to "353130",
        )
        for ((seconds, expected) in vectors) {
            assertEquals(
                "T=$seconds",
                expected,
                Totp.code(secret, seconds * 1000),
            )
        }
    }

    @Test
    fun `verify accepts the current step`() {
        val now = 1_700_000_000_000L
        val code = Totp.code(secret, now)
        assertTrue(Totp.verify(secret, code, now))
    }

    @Test
    fun `verify accepts one step either side`() {
        val now = 1_700_000_000_000L
        val previous = Totp.code(secret, now - Totp.PERIOD_MILLIS)
        val next = Totp.code(secret, now + Totp.PERIOD_MILLIS)
        assertTrue(Totp.verify(secret, previous, now))
        assertTrue(Totp.verify(secret, next, now))
    }

    @Test
    fun `verify rejects two steps away`() {
        val now = 1_700_000_000_000L
        val tooOld = Totp.code(secret, now - 2 * Totp.PERIOD_MILLIS)
        val tooNew = Totp.code(secret, now + 2 * Totp.PERIOD_MILLIS)
        assertFalse(Totp.verify(secret, tooOld, now))
        assertFalse(Totp.verify(secret, tooNew, now))
    }

    @Test
    fun `verify rejects wrong codes and malformed input`() {
        val now = 1_700_000_000_000L
        assertFalse(Totp.verify(secret, "000000", now))
        assertFalse(Totp.verify(secret, "12345", now))
        assertFalse(Totp.verify(secret, "1234567", now))
        assertFalse(Totp.verify(secret, "abcdef", now))
        assertFalse(Totp.verify(secret, "", now))
    }

    @Test
    fun `verify rejects a code for a different secret`() {
        val now = 1_700_000_000_000L
        val other = "abcdefghijklmnopqrst".toByteArray(Charsets.US_ASCII)
        val code = Totp.code(other, now)
        assertFalse(Totp.verify(secret, code, now))
    }

    @Test
    fun `generated secrets are 160-bit and unique`() {
        val first = Totp.generateSecret()
        val second = Totp.generateSecret()
        assertEquals(Totp.SECRET_BYTES, first.size)
        assertFalse(first.contentEquals(second))
    }

    @Test
    fun `base32 round-trips and decodes the rfc secret`() {
        val encoded = Totp.base32Encode(secret)
        assertEquals(secret.toList(), Totp.base32Decode(encoded)!!.toList())
        // The RFC secret encodes to a known value (with padding).
        assertEquals("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", encoded)
        // Lowercase and missing padding are tolerated.
        assertNotNull(Totp.base32Decode(encoded.lowercase().trimEnd('=')))
        // Invalid input fails cleanly.
        assertNull(Totp.base32Decode("not!base32"))
        assertNull(Totp.base32Decode(""))
    }

    @Test
    fun `otpauth uri has the expected shape`() {
        val uri = Totp.otpauthUri(secret)
        assertTrue(uri.startsWith("otpauth://totp/PHANTOM:PHANTOM?secret="))
        assertTrue(uri.contains("issuer=PHANTOM"))
        assertTrue(uri.contains("algorithm=SHA1"))
        assertTrue(uri.contains("digits=6"))
        assertTrue(uri.contains("period=30"))
    }
}
