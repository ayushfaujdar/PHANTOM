package com.phantom.auth

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Time-based one-time passwords (RFC 6238 / RFC 4226) for the second
 * login factor (Phase 5).
 *
 * Parameters (the authenticator-app defaults): HMAC-SHA1, 30-second
 * time steps, 6-digit codes. Verification accepts the current step
 * plus one step either side, so a phone clock up to ~30 s off still
 * logs in. Codes are compared in constant time.
 *
 * Pure JVM (javax.crypto) — no Android APIs, fully unit-testable.
 * The RFC 6238 test vectors are pinned in TotpTest.
 */
object Totp {

    /** Digits in each code. */
    const val DIGITS = 6

    /** One time step in millis (30 seconds). */
    const val PERIOD_MILLIS = 30_000L

    /** TOTP secret size in bytes (160-bit, per RFC 4226). */
    const val SECRET_BYTES = 20

    /** How many steps either side of the current one verify accepts. */
    const val WINDOW_STEPS = 1

    private const val HMAC_ALGORITHM = "HmacSHA1"
    private const val MODULUS = 1_000_000 // 10^6

    /** A fresh random TOTP secret (160-bit). */
    fun generateSecret(random: SecureRandom = SecureRandom()): ByteArray {
        val secret = ByteArray(SECRET_BYTES)
        random.nextBytes(secret)
        return secret
    }

    /**
     * The 6-digit code for [secret] at [timeMillis] (current step
     * only). Used to generate the expected code; see [verify] for
     * login checks.
     */
    fun code(secret: ByteArray, timeMillis: Long): String {
        return codeForStep(secret, timeMillis / PERIOD_MILLIS)
    }

    /**
     * True when [code] matches the secret at [timeMillis], accepting
     * [WINDOW_STEPS] steps either side of the current one. Rejects
     * non-6-digit input outright (still counts as a failed login
     * attempt at the caller — this function only answers yes/no).
     */
    fun verify(
        secret: ByteArray,
        code: String,
        timeMillis: Long,
        windowSteps: Int = WINDOW_STEPS,
    ): Boolean {
        if (!code.matches(Regex("\\d{6}"))) return false
        val step = timeMillis / PERIOD_MILLIS
        val candidate = code.toByteArray(Charsets.US_ASCII)
        for (offset in -windowSteps..windowSteps) {
            val expected = codeForStep(secret, step + offset)
                .toByteArray(Charsets.US_ASCII)
            if (MessageDigest.isEqual(expected, candidate)) return true
        }
        return false
    }

    /**
     * The `otpauth://` URI an authenticator app scans (or the user
     * types the secret manually). Format per the Google Authenticator
     * Key URI spec: totp, issuer PHANTOM, SHA1, 6 digits, 30 s period.
     */
    fun otpauthUri(
        secret: ByteArray,
        issuer: String = "PHANTOM",
        account: String = "PHANTOM",
    ): String {
        return "otpauth://totp/$issuer:$account" +
            "?secret=${base32Encode(secret)}" +
            "&issuer=$issuer" +
            "&algorithm=SHA1&digits=$DIGITS&period=${PERIOD_MILLIS / 1000}"
    }

    /** RFC 4648 Base32 (uppercase A–Z2–7, `=` padding). */
    fun base32Encode(bytes: ByteArray): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val out = StringBuilder()
        var buffer = 0
        var bitsLeft = 0
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bitsLeft += 8
            while (bitsLeft >= 5) {
                bitsLeft -= 5
                out.append(alphabet[(buffer shr bitsLeft) and 0x1F])
            }
        }
        if (bitsLeft > 0) {
            out.append(alphabet[(buffer shl (5 - bitsLeft)) and 0x1F])
        }
        while (out.length % 8 != 0) out.append('=')
        return out.toString()
    }

    /**
     * RFC 4648 Base32 decode. Accepts lowercase and missing padding
     * (authenticator apps vary); returns null for invalid input
     * instead of throwing.
     */
    fun base32Decode(text: String): ByteArray? {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val clean = text.trim().trimEnd('=').uppercase()
        if (clean.isEmpty()) return null
        if (clean.any { it !in alphabet }) return null
        val out = ArrayList<Byte>(clean.length * 5 / 8 + 1)
        var buffer = 0
        var bitsLeft = 0
        for (c in clean) {
            buffer = (buffer shl 5) or alphabet.indexOf(c)
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                out.add(((buffer shr bitsLeft) and 0xFF).toByte())
            }
        }
        return out.toByteArray()
    }

    /** HOTP code for one counter value (RFC 4226 dynamic truncation). */
    private fun codeForStep(secret: ByteArray, step: Long): String {
        val counter = ByteBuffer.allocate(8).putLong(step).array()
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(secret, HMAC_ALGORITHM))
        val hash = mac.doFinal(counter)
        val offset = hash[hash.size - 1].toInt() and 0x0F
        val binary = ((hash[offset].toInt() and 0x7F) shl 24) or
            ((hash[offset + 1].toInt() and 0xFF) shl 16) or
            ((hash[offset + 2].toInt() and 0xFF) shl 8) or
            (hash[offset + 3].toInt() and 0xFF)
        return "%06d".format(binary % MODULUS)
    }
}
