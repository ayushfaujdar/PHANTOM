package com.phantom.files

import com.phantom.server.FileEntry
import com.phantom.server.FileRootInfo

/**
 * In-memory [FileRepository] for JVM unit tests. SAF needs the Android
 * framework, so the real [SafFileRepository] cannot run on the JVM; this
 * implementation keeps the same path validation, resolution and error
 * semantics over a small fixed tree:
 *
 * root 1 "Downloads": sub/ (inner.txt), a.pdf, b.txt
 * root 2 "Documents": (empty)
 */
class FakeFileRepository : FileRepository {

    private sealed interface Node {
        class Dir(val children: MutableMap<String, Node> = mutableMapOf()) : Node
        class File(var bytes: ByteArray, val mime: String, val modified: Long) : Node
    }

    private val roots = listOf(
        FileRootInfo(id = 1, displayName = "Downloads", grantedAt = 1_700_000_000_000L),
        FileRootInfo(id = 2, displayName = "Documents", grantedAt = 1_700_000_000_000L),
    )

    private val trees = mutableMapOf<Long, Node.Dir>(
        1L to Node.Dir(
            mutableMapOf(
                "sub" to Node.Dir(
                    mutableMapOf(
                        "inner.txt" to Node.File(
                            "inner content".toByteArray(),
                            "text/plain",
                            1_700_000_100_000L,
                        ),
                    ),
                ),
                "a.pdf" to Node.File(
                    "%PDF-fake-content".toByteArray(),
                    "application/pdf",
                    1_700_000_200_000L,
                ),
                "b.txt" to Node.File(
                    "hello world".toByteArray(),
                    "text/plain",
                    1_700_000_300_000L,
                ),
            ),
        ),
        2L to Node.Dir(),
    )

    override suspend fun listRoots(): List<FileRootInfo> = roots

    override suspend fun listDirectory(
        rootId: Long,
        relativePath: String,
    ): FileResult<List<FileEntry>> {
        val segments = FilePaths.segments(relativePath)
            ?: return FileResult.Failed("That path is not valid inside a granted folder.")
        return when (val resolved = resolve(rootId, segments)) {
            is Resolved.Ok -> {
                val dir = resolved.node
                if (dir !is Node.Dir) return FileResult.NotDirectory
                FileResult.Ok(
                    dir.children.entries.map { (name, node) -> toEntry(name, node) }
                        .sortedWith(
                            compareByDescending<FileEntry> { it.type == "dir" }
                                .thenBy { it.name.lowercase() },
                        ),
                )
            }
            is Resolved.Error -> resolved.result
        }
    }

    override suspend fun openFile(rootId: Long, relativePath: String): FileResult<FileStream> {
        val segments = FilePaths.segments(relativePath)
            ?: return FileResult.Failed("That path is not valid inside a granted folder.")
        if (segments.isEmpty()) return FileResult.NotFound
        return when (val resolved = resolve(rootId, segments)) {
            is Resolved.Ok -> {
                val node = resolved.node
                if (node !is Node.File) return FileResult.NotFound
                FileResult.Ok(
                    FileStream(
                        stream = node.bytes.inputStream(),
                        mimeType = node.mime,
                        size = node.bytes.size.toLong(),
                        name = segments.last(),
                    ),
                )
            }
            is Resolved.Error -> resolved.result
        }
    }

    override suspend fun createFile(
        rootId: Long,
        relativePath: String,
        name: String,
        mimeType: String,
        overwrite: Boolean,
        content: java.io.InputStream,
    ): FileResult<Long> {
        if (!FilePaths.isValidName(name)) {
            return FileResult.Failed("\"$name\" is not a valid file name.")
        }
        val segments = FilePaths.segments(relativePath)
            ?: return FileResult.Failed("That path is not valid inside a granted folder.")
        return when (val resolved = resolve(rootId, segments)) {
            is Resolved.Ok -> {
                val dir = resolved.node
                if (dir !is Node.Dir) return FileResult.NotDirectory
                if (dir.children.containsKey(name) && !overwrite) {
                    return FileResult.AlreadyExists
                }
                val bytes = content.readAllBytes()
                dir.children[name] = Node.File(bytes, mimeType, System.currentTimeMillis())
                FileResult.Ok(bytes.size.toLong())
            }
            is Resolved.Error -> resolved.result
        }
    }

    override suspend fun createDirectory(
        rootId: Long,
        relativePath: String,
        name: String,
    ): FileResult<Unit> {
        if (!FilePaths.isValidName(name)) {
            return FileResult.Failed("\"$name\" is not a valid folder name.")
        }
        val segments = FilePaths.segments(relativePath)
            ?: return FileResult.Failed("That path is not valid inside a granted folder.")
        return when (val resolved = resolve(rootId, segments)) {
            is Resolved.Ok -> {
                val dir = resolved.node
                if (dir !is Node.Dir) return FileResult.NotDirectory
                if (dir.children.containsKey(name)) return FileResult.AlreadyExists
                dir.children[name] = Node.Dir()
                FileResult.Ok(Unit)
            }
            is Resolved.Error -> resolved.result
        }
    }

    override suspend fun rename(
        rootId: Long,
        relativePath: String,
        newName: String,
    ): FileResult<Unit> {
        if (!FilePaths.isValidName(newName)) {
            return FileResult.Failed("\"$newName\" is not a valid name.")
        }
        val segments = FilePaths.segments(relativePath)
            ?: return FileResult.Failed("That path is not valid inside a granted folder.")
        if (segments.isEmpty()) {
            return FileResult.Failed("A granted root itself cannot be renamed.")
        }
        return when (val resolved = resolve(rootId, segments.dropLast(1))) {
            is Resolved.Ok -> {
                val parent = resolved.node
                if (parent !is Node.Dir) return FileResult.NotFound
                val node = parent.children.remove(segments.last())
                    ?: return FileResult.NotFound
                if (parent.children.containsKey(newName)) {
                    parent.children[segments.last()] = node
                    return FileResult.AlreadyExists
                }
                parent.children[newName] = node
                FileResult.Ok(Unit)
            }
            is Resolved.Error -> resolved.result
        }
    }

    override suspend fun delete(rootId: Long, relativePath: String): FileResult<Unit> {
        val segments = FilePaths.segments(relativePath)
            ?: return FileResult.Failed("That path is not valid inside a granted folder.")
        if (segments.isEmpty()) {
            return FileResult.Failed("A granted root itself cannot be deleted here.")
        }
        return when (val resolved = resolve(rootId, segments.dropLast(1))) {
            is Resolved.Ok -> {
                val parent = resolved.node
                if (parent !is Node.Dir) return FileResult.NotFound
                val removed = parent.children.remove(segments.last())
                if (removed == null) FileResult.NotFound else FileResult.Ok(Unit)
            }
            is Resolved.Error -> resolved.result
        }
    }

    private sealed interface Resolved {
        data class Ok(val node: Node) : Resolved
        data class Error(val result: FileResult<Nothing>) : Resolved
    }

    private fun resolve(rootId: Long, segments: List<String>): Resolved {
        var current: Node = trees[rootId] ?: return Resolved.Error(FileResult.RootNotFound)
        for (segment in segments) {
            if (current !is Node.Dir) return Resolved.Error(FileResult.NotFound)
            current = current.children[segment]
                ?: return Resolved.Error(FileResult.NotFound)
        }
        return Resolved.Ok(current)
    }

    private fun toEntry(name: String, node: Node): FileEntry {
        return when (node) {
            is Node.Dir -> FileEntry(name, "dir", 0L, 0L, null)
            is Node.File -> FileEntry(name, "file", node.bytes.size.toLong(), node.modified, node.mime)
        }
    }
}
