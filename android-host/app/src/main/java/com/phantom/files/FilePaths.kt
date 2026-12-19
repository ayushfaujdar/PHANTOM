package com.phantom.files

/**
 * Pure path validation for the File Manager.
 *
 * File paths in the API are always *relative* to a granted root:
 * `""` is the root itself, `"Documents/report.pdf"` is one file inside
 * it. Absolute paths, backslashes, empty segments, `.` and `..` are all
 * rejected — and even if a bad path slipped through, resolution walks
 * document children by name, so no segment can ever escape its root.
 *
 * Pure Kotlin (no Android APIs) so unit tests exercise it on the JVM.
 */
object FilePaths {

    /**
     * Splits a relative path into segments, or returns null when the path
     * is invalid. `""` (the root itself) yields an empty list.
     */
    fun segments(path: String): List<String>? {
        if (path.isEmpty()) return emptyList()
        if (path.startsWith("/")) return null
        if (path.contains('\\')) return null
        if (path.contains('\u0000')) return null
        val parts = path.split("/")
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        return parts
    }

    /**
     * Validates a single file/folder name (mkdir, rename, upload).
     * Must be one segment: no slashes, no `.`/`..`, at most 255 chars.
     */
    fun isValidName(name: String): Boolean {
        if (name.isEmpty() || name.length > 255) return false
        if (name == "." || name == "..") return false
        if (name.contains('/') || name.contains('\\')) return false
        if (name.contains('\u0000')) return false
        return true
    }

    /** Joins segments back into a normalized relative path. */
    fun join(segments: List<String>): String = segments.joinToString("/")

    /** Parent path of a relative path, or null for the root itself. */
    fun parentOf(path: String): String? {
        val parts = segments(path) ?: return null
        if (parts.isEmpty()) return null
        return parts.dropLast(1).joinToString("/")
    }

    /** Last segment of a relative path, or null for the root itself. */
    fun fileNameOf(path: String): String? {
        val parts = segments(path) ?: return null
        return parts.lastOrNull()
    }
}
