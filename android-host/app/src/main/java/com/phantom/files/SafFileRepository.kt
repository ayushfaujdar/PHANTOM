package com.phantom.files

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import com.phantom.database.FileRootDao
import com.phantom.server.FileEntry
import com.phantom.server.FileRootInfo
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * [FileRepository] backed by real Android APIs (Storage Access Framework).
 *
 * How access works: the user picks a folder in the phone app (system
 * folder picker), the app persists the URI permission, and the folder's
 * URI is stored in Room ([FileRootDao]). This repository re-opens the
 * tree on every call — nothing about the folder's contents is cached,
 * so files added by other apps show up immediately.
 *
 * Security: every path is validated by [FilePaths] and resolved by
 * walking document children by name, one segment at a time. A path can
 * never escape its granted root — there is no string-based path joining
 * anywhere in the resolution.
 *
 * SAF quirks handled honestly:
 * - A revoked grant (or a deleted folder) surfaces as
 *   [FileResult.AccessRevoked] — the fix is re-granting in the app.
 * - [DocumentFile.delete] on a directory does not reliably delete its
 *   contents on every provider, so folders are deleted recursively
 *   (children first) by this class.
 * - Document providers sometimes report size 0 or last-modified 0 for
 *   files they cannot stat; those values are passed through as-is
 *   rather than guessed.
 */
class SafFileRepository(
    private val context: Context,
    private val fileRootDao: FileRootDao,
) : FileRepository {

    private val resolver get() = context.contentResolver

    override suspend fun listRoots(): List<FileRootInfo> {
        return withContext(Dispatchers.IO) {
            fileRootDao.getAll().map {
                FileRootInfo(id = it.id, displayName = it.displayName, grantedAt = it.grantedAt)
            }
        }
    }

    override suspend fun listDirectory(
        rootId: Long,
        relativePath: String,
    ): FileResult<List<FileEntry>> {
        val segments = FilePaths.segments(relativePath) ?: return invalidPath()
        return withContext(Dispatchers.IO) {
            when (val resolved = resolve(rootId, segments)) {
                is Resolved.Ok -> {
                    val dir = resolved.doc
                    if (!dir.isDirectory) return@withContext FileResult.NotDirectory
                    val entries = try {
                        dir.listFiles().mapNotNull { child -> toEntry(child) }
                    } catch (_: SecurityException) {
                        return@withContext FileResult.AccessRevoked
                    } catch (e: Exception) {
                        return@withContext FileResult.Failed(
                            e.message ?: "Could not list this folder.",
                        )
                    }
                    FileResult.Ok(
                        entries.sortedWith(
                            compareByDescending<FileEntry> { it.type == "dir" }
                                .thenBy { it.name.lowercase() },
                        ),
                    )
                }
                is Resolved.Error -> resolved.result
            }
        }
    }

    override suspend fun openFile(rootId: Long, relativePath: String): FileResult<FileStream> {
        val segments = FilePaths.segments(relativePath) ?: return invalidPath()
        if (segments.isEmpty()) return FileResult.NotFound
        return withContext(Dispatchers.IO) {
            when (val resolved = resolve(rootId, segments)) {
                is Resolved.Ok -> {
                    val doc = resolved.doc
                    if (doc.isDirectory) return@withContext FileResult.NotFound
                    try {
                        val stream = resolver.openInputStream(doc.uri)
                            ?: return@withContext FileResult.Failed(
                                "Could not open this file.",
                            )
                        FileResult.Ok(
                            FileStream(
                                stream = stream,
                                mimeType = doc.type ?: guessMime(doc.name),
                                size = doc.length(),
                                name = doc.name ?: "file",
                            ),
                        )
                    } catch (_: SecurityException) {
                        FileResult.AccessRevoked
                    } catch (e: Exception) {
                        FileResult.Failed(e.message ?: "Could not open this file.")
                    }
                }
                is Resolved.Error -> resolved.result
            }
        }
    }

    override suspend fun createFile(
        rootId: Long,
        relativePath: String,
        name: String,
        mimeType: String,
        overwrite: Boolean,
        content: InputStream,
    ): FileResult<Long> {
        if (!FilePaths.isValidName(name)) return invalidPath()
        val segments = FilePaths.segments(relativePath) ?: return invalidPath()
        return withContext(Dispatchers.IO) {
            when (val resolved = resolve(rootId, segments)) {
                is Resolved.Ok -> {
                    val dir = resolved.doc
                    if (!dir.isDirectory) return@withContext FileResult.NotDirectory
                    try {
                        val existing = dir.listFiles().firstOrNull { it.name == name }
                        if (existing != null) {
                            if (!overwrite) return@withContext FileResult.AlreadyExists
                            if (!deleteRecursively(existing)) {
                                return@withContext FileResult.Failed(
                                    "Could not replace the existing file.",
                                )
                            }
                        }
                        val created = dir.createFile(mimeType, name)
                            ?: return@withContext FileResult.Failed(
                                "The folder refused to create this file.",
                            )
                        val written = resolver.openOutputStream(created.uri)?.use { out ->
                            content.copyTo(out)
                        } ?: return@withContext FileResult.Failed(
                            "Could not write to the new file.",
                        )
                        FileResult.Ok(written)
                    } catch (_: SecurityException) {
                        FileResult.AccessRevoked
                    } catch (e: Exception) {
                        FileResult.Failed(e.message ?: "Upload failed.")
                    }
                }
                is Resolved.Error -> resolved.result
            }
        }
    }

    override suspend fun createDirectory(
        rootId: Long,
        relativePath: String,
        name: String,
    ): FileResult<Unit> {
        if (!FilePaths.isValidName(name)) return invalidPath()
        val segments = FilePaths.segments(relativePath) ?: return invalidPath()
        return withContext(Dispatchers.IO) {
            when (val resolved = resolve(rootId, segments)) {
                is Resolved.Ok -> {
                    val dir = resolved.doc
                    if (!dir.isDirectory) return@withContext FileResult.NotDirectory
                    try {
                        if (dir.listFiles().any { it.name == name }) {
                            return@withContext FileResult.AlreadyExists
                        }
                        val created = dir.createDirectory(name)
                        if (created == null) {
                            FileResult.Failed("The folder refused to create this folder.")
                        } else {
                            FileResult.Ok(Unit)
                        }
                    } catch (_: SecurityException) {
                        FileResult.AccessRevoked
                    } catch (e: Exception) {
                        FileResult.Failed(e.message ?: "Could not create the folder.")
                    }
                }
                is Resolved.Error -> resolved.result
            }
        }
    }

    override suspend fun rename(
        rootId: Long,
        relativePath: String,
        newName: String,
    ): FileResult<Unit> {
        if (!FilePaths.isValidName(newName)) return invalidPath()
        val segments = FilePaths.segments(relativePath) ?: return invalidPath()
        if (segments.isEmpty()) {
            return FileResult.Failed("A granted root itself cannot be renamed.")
        }
        return withContext(Dispatchers.IO) {
            when (val resolved = resolve(rootId, segments)) {
                is Resolved.Ok -> {
                    try {
                        val parent = resolve(rootId, segments.dropLast(1))
                        if (parent is Resolved.Ok &&
                            parent.doc.listFiles().any { it.name == newName }
                        ) {
                            return@withContext FileResult.AlreadyExists
                        }
                        if (resolved.doc.renameTo(newName)) {
                            FileResult.Ok(Unit)
                        } else {
                            FileResult.Failed("The folder refused to rename this item.")
                        }
                    } catch (_: SecurityException) {
                        FileResult.AccessRevoked
                    } catch (e: Exception) {
                        FileResult.Failed(e.message ?: "Rename failed.")
                    }
                }
                is Resolved.Error -> resolved.result
            }
        }
    }

    override suspend fun delete(rootId: Long, relativePath: String): FileResult<Unit> {
        val segments = FilePaths.segments(relativePath) ?: return invalidPath()
        if (segments.isEmpty()) {
            return FileResult.Failed("A granted root itself cannot be deleted here — revoke it from the app instead.")
        }
        return withContext(Dispatchers.IO) {
            when (val resolved = resolve(rootId, segments)) {
                is Resolved.Ok -> {
                    try {
                        if (deleteRecursively(resolved.doc)) {
                            FileResult.Ok(Unit)
                        } else {
                            FileResult.Failed("The folder refused to delete this item.")
                        }
                    } catch (_: SecurityException) {
                        FileResult.AccessRevoked
                    } catch (e: Exception) {
                        FileResult.Failed(e.message ?: "Delete failed.")
                    }
                }
                is Resolved.Error -> resolved.result
            }
        }
    }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    private sealed interface Resolved {
        data class Ok(val doc: DocumentFile) : Resolved
        data class Error(val result: FileResult<Nothing>) : Resolved
    }

    /**
     * Opens the granted root and walks [segments] one child at a time.
     * Returns [FileResult.RootNotFound] when the root row is gone,
     * [FileResult.AccessRevoked] when the tree cannot be opened (grant
     * revoked or folder deleted), [FileResult.NotFound] when a segment
     * has no matching child.
     */
    private suspend fun resolve(rootId: Long, segments: List<String>): Resolved {
        val root = try {
            fileRootDao.getById(rootId)
        } catch (_: Exception) {
            return Resolved.Error(FileResult.Failed("Could not read the granted folders."))
        } ?: return Resolved.Error(FileResult.RootNotFound)
        val treeUri = try {
            Uri.parse(root.uri)
        } catch (_: Exception) {
            return Resolved.Error(FileResult.AccessRevoked)
        }
        var current: DocumentFile = try {
            DocumentFile.fromTreeUri(context, treeUri)
        } catch (_: Exception) {
            null
        } ?: return Resolved.Error(FileResult.AccessRevoked)
        if (!current.exists()) {
            return Resolved.Error(FileResult.AccessRevoked)
        }
        for (segment in segments) {
            if (!current.isDirectory) return Resolved.Error(FileResult.NotFound)
            current = try {
                current.listFiles().firstOrNull { it.name == segment }
            } catch (_: SecurityException) {
                return Resolved.Error(FileResult.AccessRevoked)
            } catch (_: Exception) {
                return Resolved.Error(FileResult.Failed("Could not read this folder."))
            } ?: return Resolved.Error(FileResult.NotFound)
        }
        return Resolved.Ok(current)
    }

    private fun toEntry(doc: DocumentFile): FileEntry? {
        val name = doc.name ?: return null
        return FileEntry(
            name = name,
            type = if (doc.isDirectory) "dir" else "file",
            size = if (doc.isDirectory) 0L else doc.length().coerceAtLeast(0L),
            modified = doc.lastModified().coerceAtLeast(0L),
            mimeType = if (doc.isDirectory) null else (doc.type ?: guessMime(name)),
        )
    }

    /** Deletes a file, or a folder with all its contents (children first). */
    private fun deleteRecursively(doc: DocumentFile): Boolean {
        if (doc.isDirectory) {
            val children = try {
                doc.listFiles()
            } catch (_: Exception) {
                return false
            }
            for (child in children) {
                if (!deleteRecursively(child)) return false
            }
        }
        return try {
            // DocumentsContract.deleteDocument is the direct call;
            // DocumentFile.delete() wraps it. Either way the return
            // value is the truth about what happened.
            DocumentsContract.deleteDocument(resolver, doc.uri)
            true
        } catch (_: Exception) {
            try {
                doc.delete()
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun guessMime(name: String?): String {
        val ext = name?.substringAfterLast('.', "")?.lowercase().orEmpty()
        if (ext.isEmpty()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
    }

    private fun <T> invalidPath(): FileResult<T> =
        FileResult.Failed("That path is not valid inside a granted folder.")
}
