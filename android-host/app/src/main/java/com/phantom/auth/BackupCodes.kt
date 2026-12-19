package com.phantom.auth

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Single-use backup codes for the second login factor (Phase 5).
 *
 * When the user enables 2FA, ten backup codes are generated and shown
 * exactly once. Each code works once, in place of an authenticator
 * code, alongside the password — for the day the authenticator app is
 * unavailable. Codes are stored as SHA-256 hashes only; the plaintext
 * exists only at generation time (shown to the user) and in the login
 * request.
 *
 * Format: 10 characters from an unambiguous 32-character alphabet
 * (no 0/O, 1/I/L), displayed as two groups of five (`XXXXX-XXXXX`),
 * i.e. 50 bits of entropy per code. A code alone is useless: login
 * always requires the password first.
 */
object BackupCodes {

    /** How many codes a set contains. */
    const val COUNT = 10

    /** Characters per code (excluding the display dash). */
    const val CODE_LENGTH = 10

    /** Unambiguous alphabet: no 0/O, 1/I/L. */
    private const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"

    /**
     * Generates a fresh set of [COUNT] codes in display format
     * (`XXXXX-XXXXX`). The caller stores only [hashCode] of each.
     */
    fun generate(random: SecureRandom = SecureRandom()): List<String> {
        val codes = LinkedHashSet<String>()
        while (codes.size < COUNT) {
            val chars = CharArray(CODE_LENGTH) {
                ALPHABET[random.nextInt(ALPHABET.length)]
            }
            val raw = String(chars)
            codes.add(raw.substring(0, 5) + "-" + raw.substring(5))
        }
        return codes.toList()
    }

    /**
     * Normalises user input for comparison: strips dashes and
     * whitespace, uppercases. "ab12c-d345e" and "AB12CD345E" are the
     * same code.
     */
    fun normalize(code: String): String {
        return code.filter { it.isLetterOrDigit() }.uppercase()
    }

    /** SHA-256 hex of the normalised code — the stored form. */
    fun hashCode(code: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalize(code).toByteArray(Charsets.US_ASCII))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
