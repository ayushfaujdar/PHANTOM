package com.phantom.auth

/**
 * Password + TOTP login models (Phase 5, public-route auth).
 *
 * Login is the remote path: any browser, no phone approval. It is
 * guarded by a password the owner sets in the app (stored only as a
 * PBKDF2 hash) plus a TOTP code from an authenticator app (or a
 * single-use backup code). Pairing (Phase 2) stays as the alternate
 * local path — it still needs an approval tap on the phone.
 *
 * Security rules for this package:
 * - Login errors never distinguish a wrong password from a wrong
 *   second factor: the wire error is always the generic `invalid_login`.
 *   (The on-phone audit log may record the reason — only the owner
 *   reads it — but the browser never learns which half was wrong.)
 * - No username exists (single-user device), so there is nothing to
 *   enumerate: the only question is whether the credentials are right.
 */

/**
 * The login credential state, persisted as the single row of the
 * `security_credentials` table (id = 1). The TOTP secret is stored
 * encrypted (see [SecretProtector]); the password only as its hash.
 */
data class SecurityCredentials(
    /** PBKDF2 hash string, or null when no password is set yet. */
    val passwordHash: String?,
    /** Epoch millis the password was last set or changed, or null. */
    val passwordChangedAt: Long?,
    /** Keystore-encrypted TOTP secret (Base64), or null. */
    val totpSecretCiphertext: String?,
    /** True once 2FA enrollment is confirmed. */
    val totpEnabled: Boolean,
    /** Epoch millis 2FA was enabled, or null. */
    val totpEnabledAt: Long?,
    /** Epoch millis of the last successful password login, or null. */
    val lastLoginAt: Long?,
    /** Remote host of the last successful password login, or null. */
    val lastLoginIp: String?,
) {
    companion object {
        /** Fresh install: nothing set up yet. */
        val EMPTY = SecurityCredentials(
            passwordHash = null,
            passwordChangedAt = null,
            totpSecretCiphertext = null,
            totpEnabled = false,
            totpEnabledAt = null,
            lastLoginAt = null,
            lastLoginIp = null,
        )
    }
}

/** Outcome of POST /api/v1/auth/login. */
sealed interface LoginResult {
    /** Login succeeded; the browser stores the token like a pairing. */
    data class Success(
        val token: String,
        val expiresAt: Long,
        /** Unused backup codes left, or null when 2FA is off. */
        val backupCodesRemaining: Int?,
        /** True when a backup code (not the authenticator) was used. */
        val usedBackupCode: Boolean,
    ) : LoginResult

    /** Wrong password, wrong/missing second factor, or both — the
     *  browser is told nothing more specific than this. */
    data object InvalidLogin : LoginResult

    /** No password has been set in the app yet; remote login cannot
     *  work until the owner sets one. */
    data object PasswordNotSet : LoginResult

    /** Too many failed logins (per-IP or per-account); try again later. */
    data class RateLimited(val retryAfterSeconds: Long) : LoginResult
}

/** Outcome of setting or changing the login password (app only). */
sealed interface PasswordChangeResult {
    /** Password stored (setup or change). */
    data object Ok : PasswordChangeResult

    /** The current password did not match (change only). */
    data object WrongCurrentPassword : PasswordChangeResult

    /** Change attempted before any password was set — use setup. */
    data object NoPasswordSet : PasswordChangeResult

    /** Setup attempted when a password already exists — use change. */
    data object AlreadySet : PasswordChangeResult

    /** The new password fails the policy; [strength] says why. */
    data class TooWeak(val strength: PasswordStrength) : PasswordChangeResult
}

/** A TOTP enrollment in progress: what the app shows the user. */
data class TotpEnrollment(
    /** otpauth:// URI, rendered as a QR code for the authenticator app. */
    val otpauthUri: String,
    /** Base32 secret, for manual entry (shown grouped in the UI). */
    val manualCode: String,
)

/** Outcome of confirming a TOTP enrollment with a code. */
sealed interface TotpConfirmResult {
    /** 2FA is now on; these backup codes are shown to the user once. */
    data class Enabled(val backupCodes: List<String>) : TotpConfirmResult

    /** The code did not match; enrollment stays open, try again. */
    data object InvalidCode : TotpConfirmResult

    /** No enrollment is in progress (expired or never started). */
    data object NoEnrollmentInProgress : TotpConfirmResult
}

/** Login security state for the phone app's Security card. */
data class LoginSecurityState(
    /** A login password has been set. */
    val passwordSet: Boolean,
    /** 2FA enrollment is confirmed. */
    val totpEnabled: Boolean,
    /** The stored TOTP secret decrypts. False when 2FA is on but the
     *  Keystore key was lost (e.g. lock-screen change) — login with
     *  2FA cannot work until the owner resets it from the app. */
    val totpUsable: Boolean,
    /** Unused backup codes remaining (0 when 2FA is off). */
    val backupCodesRemaining: Int,
    /** Epoch millis of the last successful password login, or null. */
    val lastLoginAt: Long?,
    /** Remote host of the last successful password login, or null. */
    val lastLoginIp: String?,
)
