package com.phantom.auth

import java.util.Base64

/**
 * Test-only [SecretProtector]: Base64 round-trip, no encryption.
 *
 * The real implementation ([KeystoreSecretProtector]) needs the
 * Android Keystore, which does not exist on the JVM. Tests use this
 * fake so the login/TOTP flows run in-process; it proves the
 * protect/unprotect contract (a value round-trips, a foreign value
 * fails), not the cryptography — the Keystore implementation is
 * verified on the phone after install (README checklist).
 *
 * NEVER use this in production code: it stores the TOTP secret in
 * reversible form.
 */
class TestSecretProtector : SecretProtector {

    override fun protect(plaintext: ByteArray): String {
        return Base64.getEncoder().withoutPadding().encodeToString(plaintext)
    }

    override fun unprotect(ciphertext: String): ByteArray? {
        return try {
            Base64.getDecoder().decode(ciphertext)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
