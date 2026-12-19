package com.phantom.files

import com.phantom.server.FileEntry
import com.phantom.server.FileRootInfo
import java.io.InputStream

/**
 * Access to user-granted folders (Storage Access Framework).
 *
 * The production implementation ([SafFileRepository]) reads real SAF
 * document trees. Unit tests inject a fake so the Ktor routes can be
 * exercised on the JVM without a device or emulator.
 *
 * Every operation is scoped to one granted root (a Room row id) plus a
 * relative path inside it. Paths are validated by [FilePaths] and
 * resolved by walking document children by name, so `..` traversal is
 * structurally impossible — no path can escape its root.
 *
 * All methods are suspend: SAF calls are blocking I/O.
 */
interface FileRepository {

    /** Folders the user granted via the system folder picker. */
    suspend fun listRoots(): List<FileRootInfo>

    /** Lists one folder's entries ("" lists the root itself). */
    suspend fun listDirectory(rootId: Long, relativePath: String): FileResult<List<FileEntry>>

    /** Opens one file for streaming. The caller must close the stream. */
    suspend fun openFile(rootId: Long, relativePath: String): FileResult<FileStream>

    /**
     * Writes a file into a folder. When a file with the same name already
     * exists and [overwrite] is false, returns [FileResult.AlreadyExists]
     * and writes nothing; the dashboard asks the user, then retries with
     * overwrite = true.
     */
    suspend fun createFile(
        rootId: Long,
        relativePath: String,
        name: String,
        mimeType: String,
        overwrite: Boolean,
        content: InputStream,
    ): FileResult<Long>

    /** Creates a subfolder. */
    suspend fun createDirectory(
        rootId: Long,
        relativePath: String,
        name: String,
    ): FileResult<Unit>

    /** Renames one file or folder (same parent, new name only). */
    suspend fun rename(
        rootId: Long,
        relativePath: String,
        newName: String,
    ): FileResult<Unit>

    /**
     * Deletes one file or folder (folders are deleted with their
     * contents). The dashboard asks the user to confirm first; the route
     * additionally requires a confirmation flag.
     */
    suspend fun delete(rootId: Long, relativePath: String): FileResult<Unit>
}

/** An open file, ready to stream. The caller must close [stream]. */
data class FileStream(
    val stream: InputStream,
    /** MIME type, e.g. "application/pdf". */
    val mimeType: String,
    /** File size in bytes (may be 0 when the provider does not report it). */
    val size: Long,
    /** File name, for Content-Disposition. */
    val name: String,
)

/**
 * Outcome of a file operation. The route layer maps these to HTTP
 * statuses; no operation ever claims success it did not achieve.
 */
sealed interface FileResult<out T> {
    /** Success, carrying the operation's value. */
    data class Ok<T>(val value: T) : FileResult<T>

    /** No granted root with that id (or it was revoked in the app). */
    data object RootNotFound : FileResult<Nothing>

    /** No file or folder at that path inside the root. */
    data object NotFound : FileResult<Nothing>

    /** The path exists but is not a directory (listing/creation target). */
    data object NotDirectory : FileResult<Nothing>

    /**
     * The folder is no longer accessible — the user revoked the grant in
     * system settings, or the folder was deleted. Re-grant it from the
     * PHANTOM app to restore access.
     */
    data object AccessRevoked : FileResult<Nothing>

    /** A file with that name already exists (upload without overwrite). */
    data object AlreadyExists : FileResult<Nothing>

    /** The operation failed for another reason. */
    data class Failed(val message: String) : FileResult<Nothing>
}
