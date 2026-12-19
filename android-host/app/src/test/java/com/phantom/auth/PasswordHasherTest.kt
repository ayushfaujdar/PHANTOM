package com.phantom.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM unit tests for [PasswordHasher] (PBKDF2-HMAC-SHA256). */
class PasswordHasherTest {

    @Test
    fun `hash and verify round-trip`() {
        val hash = PasswordHasher.hash("correct horse battery staple")
        assertTrue(PasswordHasher.verify("correct horse battery staple", hash))
    }

    @Test
    fun `wrong password fails verification`() {
        val hash = PasswordHasher.hash("correct horse battery staple")
        assertFalse(PasswordHasher.verify("correct horse battery staples", hash))
        assertFalse(PasswordHasher.verify("", hash))
        assertFalse(PasswordHasher.verify("CORRECT HORSE BATTERY STAPLE", hash))
    }

    @Test
    fun `same password hashes differently each time (fresh salt)`() {
        val first = PasswordHasher.hash("same password 12345")
        val second = PasswordHasher.hash("same password 12345")
        assertNotEquals(first, second)
        assertTrue(PasswordHasher.verify("same password 12345", first))
        assertTrue(PasswordHasher.verify("same password 12345", second))
    }

    @Test
    fun `hash format carries algorithm iterations salt and hash`() {
        val hash = PasswordHasher.hash("some password here")
        val parts = hash.split("$")
        assertEquals(4, parts.size)
        assertEquals("pbkdf2-sha256", parts[0])
        assertEquals(PasswordHasher.ITERATIONS, parts[1].toInt())
        assertTrue(parts[2].isNotEmpty())
        assertTrue(parts[3].isNotEmpty())
    }

    @Test
    fun `malformed stored values fail verification without throwing`() {
        assertFalse(PasswordHasher.verify("password", ""))
        assertFalse(PasswordHasher.verify("password", "not-a-hash"))
        assertFalse(PasswordHasher.verify("password", "pbkdf2-sha256\$abc\$x\$y"))
        assertFalse(PasswordHasher.verify("password", "pbkdf2-sha256\$210000\$!!!\$???"))
        assertFalse(PasswordHasher.verify("password", "argon2\$1\$x\$y"))
    }

    @Test
    fun `policy requires twelve characters`() {
        assertFalse(PasswordHasher.evaluate("short1!").meetsMinimum)
        assertFalse(PasswordHasher.evaluate("eleven char").meetsMinimum)
        assertTrue(PasswordHasher.evaluate("twelve chars").meetsMinimum)
        assertTrue(
            PasswordHasher.evaluate("correct horse battery staple").meetsMinimum,
        )
    }

    @Test
    fun `policy scores length and character classes`() {
        val weak = PasswordHasher.evaluate("alllowercase12")
        assertTrue(weak.meetsMinimum)
        assertTrue(weak.hasLower)
        assertTrue(weak.hasDigit)
        assertFalse(weak.hasUpper)
        assertFalse(weak.hasSymbol)
        assertTrue(weak.score < 4)
        assertTrue(weak.guidance.any { it.contains("uppercase", ignoreCase = true) })

        val strong = PasswordHasher.evaluate("Correct-Horse-99-Staple")
        assertEquals(4, strong.score)
        assertTrue(strong.guidance.isEmpty())
    }

    @Test
    fun `long passphrase without symbols passes the gate`() {
        // A long passphrase of plain words is a good password; the
        // character classes are guidance, never a requirement.
        val strength = PasswordHasher.evaluate("correct horse battery staple")
        assertTrue(strength.meetsMinimum)
        assertFalse(strength.hasDigit)
        assertFalse(strength.hasSymbol)
    }
}
