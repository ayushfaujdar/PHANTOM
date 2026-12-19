package com.phantom.server

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Short-lived tokens for single resources (Phase 3).
 *
 * Problem: `<img>`, `<video>`, `<iframe>` and plain anchor downloads
 * cannot send an `Authorization` header, so the dashboard cannot use
 * the session token to load a thumbnail, play a video, preview a PDF
 * or download a file. Putting the 30-day session token in a URL query
 * would leak it into browser history and server logs.
 *
 * Answer: the dashboard asks the (authenticated) API for a view token
 * for one resource — `media:123` or `file:1:Documents/report.pdf` —
 * and appends it as `?t=...` to that resource's URL. The token is
 * random, bound to exactly one resource, and expires within minutes.
 * It grants nothing else: it cannot list media, browse files, or call
 * any other endpoint, and it is useless after expiry.
 *
 * Like pairing codes, view tokens live in memory only (they expire
 * within minutes) and only their SHA-256 hash is stored.
 *
 * @param clock current epoch millis; injectable so tests can move time.
 * @param ttlMillis how long a token stays valid (10 minutes default).
 */
class ViewTokenService(
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
) {

    companion object {
        /** View tokens live 10 minutes — long enough to play a video. */
        const val DEFAULT_TTL_MILLIS = 10 * 60 * 1000L

        /** View tokens are "vt_" + base64url(24 random bytes). */
        const val TOKEN_PREFIX = "vt_"

        /** Resource key for a media item's thumbnail/stream. */
        fun mediaResource(mediaId: Long): String = "media:$mediaId"

        /** Resource key for a file download/preview. */
        fun fileResource(rootId: Long, relativePath: String): String =
            "file:$rootId:$relativePath"

        private fun hashToken(rawToken: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(rawToken.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }

    private val secureRandom = SecureRandom()
    private val lock = Any()

    private data class Entry(val resource: String, val expiresAt: Long)

    /** Token hash → entry. Guarded by [lock]. */
    private val tokens = mutableMapOf<String, Entry>()

    /** Creates a token for [resource]; returns the raw token and expiry. */
    fun create(resource: String): Pair<String, Long> {
        val bytes = ByteArray(24)
        secureRandom.nextBytes(bytes)
        val token = TOKEN_PREFIX + java.util.Base64.getUrlEncoder()
            .withoutPadding().encodeToString(bytes)
        val expiresAt = clock() + ttlMillis
        synchronized(lock) {
            pruneLocked(clock())
            tokens[hashToken(token)] = Entry(resource, expiresAt)
        }
        return token to expiresAt
    }

    /**
     * True when [token] is valid for [resource] right now. A token for
     * another resource, an unknown token, or an expired token all fail.
     * Tokens are multi-use within their lifetime (a video element makes
     * several range requests for one playback).
     */
    fun validate(token: String, resource: String): Boolean {
        if (!token.startsWith(TOKEN_PREFIX)) return false
        val now = clock()
        synchronized(lock) {
            pruneLocked(now)
            val entry = tokens[hashToken(token)] ?: return false
            return entry.resource == resource && entry.expiresAt > now
        }
    }

    /** Drops expired tokens. Caller must hold [lock]. */
    private fun pruneLocked(now: Long) {
        tokens.entries.removeIf { it.value.expiresAt <= now }
    }
}
