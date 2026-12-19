package com.phantom.search

import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Download / readiness state of the on-device search model. */
sealed interface ModelState {
    /** No model files present (or incomplete). Search is unavailable. */
    data object NotDownloaded : ModelState

    /** Download in progress. [progress] is 0..1 across all files. */
    data class Downloading(val progress: Float, val downloadedBytes: Long) : ModelState

    /** All files present, sizes match, checksums verified at download time. */
    data object Ready : ModelState

    /** Download or verification failed — [message] says why; retry is allowed. */
    data class Failed(val message: String) : ModelState
}

/**
 * Owns the on-device search model files: downloads them once, on demand,
 * from Hugging Face, verifies each file's size and SHA-256 checksum, and
 * stores them in the app's private files directory (`filesDir/search/`).
 *
 * - Downloads go to a `.tmp` file first and are only renamed into place
 *   after verification, so a failed or interrupted download never leaves
 *   a corrupt file that looks ready. A leftover `.tmp` file is deleted
 *   on the next start.
 * - The download runs in this manager's own scope (not tied to any
 *   Activity), so it survives rotation; the user is asked to keep the
 *   app open for the one-time ~65 MB download.
 * - If the model files are deleted (via [deleteModel], to free space),
 *   search becomes unavailable again until re-downloaded; stored
 *   embeddings are kept (they are keyed by model version and reused).
 */
class ModelManager(modelDir: File) {

    private val dir: File = modelDir
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<ModelState>(initialState())
    private var downloadJob: Job? = null

    /** Observable download/readiness state. */
    val state: StateFlow<ModelState> = _state.asStateFlow()

    /** Directory holding the model files (for the embedder). */
    val modelDir: File get() = dir

    /** True when all files are present with matching sizes. */
    fun isReady(): Boolean = state.value == ModelState.Ready

    /** Refresh the state from disk (e.g. after the app restarts). */
    fun refresh() {
        if (_state.value is ModelState.Downloading) return
        _state.value = initialState()
    }

    /**
     * Report that the model files exist but ONNX Runtime could not load
     * them (corrupt download). The state becomes Failed so the UI can
     * offer a delete + re-download instead of pretending the model is
     * ready.
     */
    fun reportLoadFailure(message: String) {
        if (_state.value !is ModelState.Downloading) {
            _state.value = ModelState.Failed(message)
        }
    }

    /** Start (or resume) the model download. No-op if already ready or downloading. */
    fun startDownload() {
        if (_state.value is ModelState.Downloading || _state.value is ModelState.Ready) return
        downloadJob = scope.launch {
            _state.value = ModelState.Downloading(0f, 0L)
            try {
                downloadAll()
                _state.value = ModelState.Ready
            } catch (e: Exception) {
                if (isActive) {
                    Log.w(TAG, "Model download failed", e)
                    _state.value = ModelState.Failed(e.message ?: "Download failed")
                }
                // If cancelled, the state is reset by cancelDownload().
            }
        }
    }

    /** Cancel an in-progress download. Partial `.tmp` files are discarded. */
    suspend fun cancelDownload() {
        downloadJob?.cancelAndJoin()
        downloadJob = null
        if (_state.value is ModelState.Downloading) {
            deleteTempFiles()
            _state.value = initialState()
        }
    }

    /** Delete all model files (frees ~65 MB). Embeddings are kept. */
    suspend fun deleteModel() = withContext(Dispatchers.IO) {
        cancelDownload()
        SearchModel.FILES.forEach { file ->
            File(dir, file.name).delete()
        }
        deleteTempFiles()
        _state.value = ModelState.NotDownloaded
    }

    private fun initialState(): ModelState {
        deleteTempFiles()
        val allPresent = SearchModel.FILES.all { file ->
            val local = File(dir, file.name)
            local.exists() && local.length() == file.sizeBytes
        }
        return if (allPresent) ModelState.Ready else ModelState.NotDownloaded
    }

    private fun deleteTempFiles() {
        dir.listFiles()?.filter { it.name.endsWith(".tmp") }?.forEach { it.delete() }
    }

    /**
     * Download every file that is missing or has the wrong size, verifying
     * size + SHA-256 before moving it into place. Already-verified files
     * are skipped, so a retry after a failure resumes cheaply.
     */
    private suspend fun downloadAll() = withContext(Dispatchers.IO) {
        dir.mkdirs()
        var downloadedSoFar = SearchModel.FILES
            .filter { File(dir, it.name).let { f -> f.exists() && f.length() == it.sizeBytes } }
            .sumOf { it.sizeBytes }
        for (file in SearchModel.FILES) {
            ensureActive()
            val target = File(dir, file.name)
            if (target.exists() && target.length() == file.sizeBytes) continue
            val tmp = File(dir, file.name + ".tmp")
            downloadFile(file, tmp) { bytes ->
                val total = downloadedSoFar + bytes
                _state.value = ModelState.Downloading(
                    (total.toFloat() / SearchModel.TOTAL_SIZE).coerceIn(0f, 1f),
                    total,
                )
            }
            verifyFile(tmp, file)
            if (!tmp.renameTo(target)) {
                tmp.delete()
                throw IllegalStateException("Could not store ${file.name}")
            }
            downloadedSoFar += file.sizeBytes
        }
    }

    private suspend fun downloadFile(
        file: SearchModel.ModelFile,
        dest: File,
        onBytes: (Long) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val connection = (URL(file.url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true // huggingface.co/resolve redirects to the CDN
            connectTimeout = 30_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "PHANTOM-SmartSearch/0.4.0")
        }
        try {
            val responseCode = connection.responseCode
            if (responseCode != HttpURLConnection.HTTP_OK) {
                throw IllegalStateException(
                    "Download of ${file.name} failed: HTTP $responseCode",
                )
            }
            val contentLength = connection.contentLengthLong
            if (contentLength > 0 && contentLength != file.sizeBytes) {
                throw IllegalStateException(
                    "Download of ${file.name}: server reports $contentLength bytes, " +
                        "expected ${file.sizeBytes}",
                )
            }
            var bytesRead = 0L
            connection.inputStream.use { input ->
                FileOutputStream(dest).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        bytesRead += read
                        onBytes(bytesRead)
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun verifyFile(file: File, expected: SearchModel.ModelFile) {
        if (file.length() != expected.sizeBytes) {
            file.delete()
            throw IllegalStateException(
                "${expected.name}: downloaded ${file.length()} bytes, " +
                    "expected ${expected.sizeBytes}",
            )
        }
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            var read: Int
            while (input.read(buffer).also { read = it } >= 0) {
                digest.update(buffer, 0, read)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (actual != expected.sha256) {
            file.delete()
            throw IllegalStateException(
                "${expected.name}: checksum mismatch — the download may be " +
                    "corrupt. Please retry.",
            )
        }
    }

    companion object {
        private const val TAG = "ModelManager"
    }
}
