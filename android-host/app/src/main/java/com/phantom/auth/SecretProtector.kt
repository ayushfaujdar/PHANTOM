package com.phantom.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Protects a small secret (the TOTP secret) at rest.
 *
 * The production implementation encrypts with AES-256-GCM under a key
 * held in the Android Keystore, so the key material never leaves the
 * Keystore (hardware-backed on most devices) and the ciphertext stored
 * in Room is useless without it. The wire format is Base64 of
 * `IV (12 bytes) || ciphertext+tag`.
 *
 * The Keystore key deliberately has NO user-authentication requirement:
 * the server must verify TOTP codes while the phone is locked (remote
 * login happens without touching the phone). The protection here is
 * against offline extraction of the database, not against a running
 * device — an attacker with code execution on the unlocked phone can
 * call this same API, as with any app secret.
 *
 * Unit tests use a plaintext test implementation (see
 * test/.../auth/TestSecretProtector.kt) because the Keystore needs the
 * Android framework.
 */
interface SecretProtector {

    /** Encrypts [plaintext]; returns Base64(iv || ciphertext). */
    fun protect(plaintext: ByteArray): String

    /** Decrypts a value from [protect]; null when it cannot be
     *  decrypted (wrong key, tampered data, key invalidated). */
    fun unprotect(ciphertext: String): ByteArray?
}

/** Keystore-backed [SecretProtector] (production). */
class KeystoreSecretProtector(context: Context) : SecretProtector {

    private val appContext = context.applicationContext

    override fun protect(plaintext: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plaintext)
        val combined = ByteArray(iv.size + encrypted.size)
        iv.copyInto(combined)
        encrypted.copyInto(combined, iv.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    override fun unprotect(ciphertext: String): ByteArray? {
        return try {
            val combined = Base64.decode(ciphertext, Base64.NO_WRAP)
            if (combined.size <= GCM_IV_BYTES) return null
            val iv = combined.copyOfRange(0, GCM_IV_BYTES)
            val encrypted = combined.copyOfRange(GCM_IV_BYTES, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                getOrCreateKey(),
                GCMParameterSpec(GCM_TAG_BITS, iv),
            )
            cipher.doFinal(encrypted)
        } catch (_: Exception) {
            // Wrong key, tampered ciphertext, invalidated key (e.g. the
            // lock screen changed): fail closed, the caller treats the
            // TOTP secret as unavailable and the owner resets 2FA.
            null
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)
            ?.secretKey?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {
        private const val KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "phantom_totp_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
    }
}
