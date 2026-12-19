package com.phantom.auth

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Password hashing and policy for remote login (Phase 5).
 *
 * Hashing is PBKDF2-HMAC-SHA256 with 210,000 iterations (the OWASP
 * 2023 recommendation for PBKDF2-HMAC-SHA256), a random 32-byte salt
 * and a 32-byte output. Only the encoded hash string is ever stored —
 * the plaintext password is never persisted or logged.
 *
 * Stored format (all parts needed to re-derive the hash):
 * `pbkdf2-sha256$<iterations>$<base64 salt>$<base64 hash>`
 *
 * Pure JVM (javax.crypto + java.util.Base64) — no Android APIs, so
 * this is fully unit-testable on the JVM.
 */
object PasswordHasher {

    /** Minimum password length, enforced on setup and change. */
    const val MIN_LENGTH = 12

    /** PBKDF2 iterations. Higher is slower to brute-force and slower
     *  to verify; 210k is ~100–300 ms per login on a phone. */
    const val ITERATIONS = 210_000

    /** Salt size in bytes (256-bit, generated per password). */
    const val SALT_BYTES = 32

    /** Derived-key size in bytes. */
    const val HASH_BYTES = 32

    private const val ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val PREFIX = "pbkdf2-sha256"

    /**
     * Hashes [password] with a fresh random salt. Returns the encoded
     * hash string for storage. The caller must validate the password
     * against [evaluate] first — this function hashes anything.
     */
    fun hash(password: String): String {
        val salt = ByteArray(SALT_BYTES)
        SecureRandom().nextBytes(salt)
        val derived = derive(password, salt, ITERATIONS)
        return "$PREFIX\$$ITERATIONS\$${b64(salt)}\$${b64(derived)}"
    }

    /**
     * Verifies [password] against a stored hash string. Returns false
     * for a wrong password AND for a malformed stored value (never
     * throws). Comparison is constant-time (MessageDigest.isEqual) so
     * a wrong password does not leak how many bytes matched.
     */
    fun verify(password: String, stored: String): Boolean {
        val parts = stored.split("$")
        if (parts.size != 4 || parts[0] != PREFIX) return false
        val iterations = parts[1].toIntOrNull() ?: return false
        if (iterations <= 0) return false
        val salt = try {
            b64decode(parts[2])
        } catch (_: IllegalArgumentException) {
            return false
        }
        val expected = try {
            b64decode(parts[3])
        } catch (_: IllegalArgumentException) {
            return false
        }
        if (expected.size != HASH_BYTES) return false
        val actual = try {
            derive(password, salt, iterations)
        } catch (_: Exception) {
            return false
        }
        return MessageDigest.isEqual(actual, expected)
    }

    /**
     * Evaluates a password against the policy. [meetsMinimum] is the
     * only hard gate (length >= [MIN_LENGTH]); the character-class
     * checks and [guidance] are strength advice shown in the UI, not
     * requirements — a long passphrase of plain words is a good
     * password and must not be rejected for lacking a symbol.
     */
    fun evaluate(password: String): PasswordStrength {
        val hasLower = password.any { it.isLowerCase() }
        val hasUpper = password.any { it.isUpperCase() }
        val hasDigit = password.any { it.isDigit() }
        // Whitespace (passphrase separators) is not a symbol for the
    // checklist: the guidance suggests punctuation like !@#.
    val hasSymbol = password.any { !it.isLetterOrDigit() && !it.isWhitespace() }
        val classes = listOf(hasLower, hasUpper, hasDigit, hasSymbol).count { it }
        val meetsMinimum = password.length >= MIN_LENGTH
        // Score 0–4: length gate, extra length, class variety, full variety.
        var score = 0
        if (meetsMinimum) score++
        if (password.length >= 16) score++
        if (classes >= 3) score++
        if (classes == 4) score++
        val guidance = buildList {
            if (!meetsMinimum) {
                add("At least $MIN_LENGTH characters (currently ${password.length})")
            }
            if (password.length in MIN_LENGTH..<16) {
                add("Longer is stronger — 16+ characters is better")
            }
            if (!hasUpper) add("Add an uppercase letter")
            if (!hasLower) add("Add a lowercase letter")
            if (!hasDigit) add("Add a number")
            if (!hasSymbol) add("Add a symbol, e.g. ! # -")
        }
        return PasswordStrength(
            meetsMinimum = meetsMinimum,
            length = password.length,
            hasLower = hasLower,
            hasUpper = hasUpper,
            hasDigit = hasDigit,
            hasSymbol = hasSymbol,
            score = score,
            guidance = guidance,
        )
    }

    private fun derive(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, HASH_BYTES * 8)
        return SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).encoded
    }

    private fun b64(bytes: ByteArray): String =
        Base64.getEncoder().withoutPadding().encodeToString(bytes)

    private fun b64decode(text: String): ByteArray =
        Base64.getDecoder().decode(text)
}

/**
 * Result of [PasswordHasher.evaluate]: the hard gate plus strength
 * advice for the setup UI.
 */
data class PasswordStrength(
    /** True when the password satisfies the enforced policy. */
    val meetsMinimum: Boolean,
    val length: Int,
    val hasLower: Boolean,
    val hasUpper: Boolean,
    val hasDigit: Boolean,
    val hasSymbol: Boolean,
    /** 0 (weak) to 4 (strong). Advisory only, never a gate. */
    val score: Int,
    /** Human-readable suggestions; empty for a strong password. */
    val guidance: List<String>,
)
