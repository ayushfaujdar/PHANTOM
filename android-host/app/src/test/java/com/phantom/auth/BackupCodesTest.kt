package com.phantom.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM unit tests for [BackupCodes]. */
class BackupCodesTest {

    @Test
    fun `generation produces ten unique display-formatted codes`() {
        val codes = BackupCodes.generate()
        assertEquals(BackupCodes.COUNT, codes.size)
        assertEquals(BackupCodes.COUNT, codes.toSet().size)
        for (code in codes) {
            assertTrue(
                "code $code must be XXXXX-XXXXX",
                code.matches(Regex("[A-Z2-9]{5}-[A-Z2-9]{5}")),
            )
            // No ambiguous characters (0/O, 1/I/L).
            assertTrue(code.none { it in "01OIL" })
        }
    }

    @Test
    fun `two generations differ`() {
        assertNotEquals(BackupCodes.generate(), BackupCodes.generate())
    }

    @Test
    fun `hash is stable and input-insensitive`() {
        val hash = BackupCodes.hashCode("AB12C-D345E")
        assertEquals(hash, BackupCodes.hashCode("ab12c-d345e"))
        assertEquals(hash, BackupCodes.hashCode("AB12CD345E"))
        assertEquals(hash, BackupCodes.hashCode(" ab12c d345e "))
        assertNotEquals(hash, BackupCodes.hashCode("AB12C-D345F"))
        // SHA-256 hex: 64 lowercase hex chars.
        assertTrue(hash.matches(Regex("[0-9a-f]{64}")))
    }
}
