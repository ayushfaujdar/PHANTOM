package com.phantom.search

import android.util.Log
import com.phantom.database.MediaEmbeddingDao
import com.phantom.database.MediaEmbeddingEntity
import com.phantom.media.MediaQuery
import com.phantom.media.MediaRepository
import com.phantom.server.MediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

/** Progress state of the Smart Search index build. */
sealed interface IndexingState {
    /** No indexing job running. [indexed]/[total] are the last known counts. */
    data class Idle(val indexed: Int, val total: Int) : IndexingState

    /** A build is running. */
    data class Indexing(val indexed: Int, val total: Int) : IndexingState

    /** A build finished. [skipped] photos failed to embed (corrupt thumbnails etc.). */
    data class Completed(val indexed: Int, val total: Int, val skipped: Int) : IndexingState

    /** A build was cancelled by the user; progress so far is kept. */
    data class Cancelled(val indexed: Int, val total: Int) : IndexingState

    /** A build failed (model missing, photo access denied, …). */
    data class Failed(val message: String, val indexed: Int, val total: Int) : IndexingState
}

/**
 * Builds the Smart Search embedding index: embeds every photo's 512px
 * thumbnail (videos by their thumbnail frame) and stores the vectors in
 * Room, in small batches.
 *
 * - **User-triggered**: indexing only starts when the user taps "Build
 *   search index" in the app — never silently in the background.
 * - **Batched**: 25 photos per batch, each batch committed to Room
 *   before the next starts, with a short yield between batches so the
 *   job does not hog the CPU or drain the battery in one go.
 * - **Resumable**: already-indexed photos are skipped, so an interrupted
 *   run picks up where it left off. Progress survives app restarts
 *   because every batch is committed immediately.
 * - **Incremental**: after the first pass, only new or changed photos
 *   are indexed. Embeddings for deleted photos are pruned at run start,
 *   and embeddings from an older model version are dropped (the model
 *   version is part of every row).
 * - **Cancellable**: [cancel] stops the job at the next batch boundary;
 *   committed progress is kept.
 * - **Tolerant**: one corrupt thumbnail does not fail the run — the
 *   photo is skipped and counted in the final [IndexingState.Completed].
 *
 * The job runs in the caller's scope — in production, the foreground
 * service's scope, so Android keeps it alive while indexing.
 */
class SearchIndexer(
    private val media: MediaRepository,
    private val dao: MediaEmbeddingDao,
    private val embedderProvider: suspend () -> Embedder?,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val batchDelayMs: Long = 50L,
    /**
     * Logging sink. Defaults to android.util.Log; unit tests pass a
     * no-op because android.util.Log throws "Stub!" on the JVM.
     */
    private val log: (String, Throwable?) -> Unit =
        { message, error -> Log.w(TAG, message, error) },
) {
    private val _state = MutableStateFlow<IndexingState>(IndexingState.Idle(0, 0))
    private var job: Job? = null

    /** Observable indexing state (also drives the service notification). */
    val state: StateFlow<IndexingState> = _state.asStateFlow()

    /** True while a build is running. */
    fun isRunning(): Boolean = job?.isActive == true

    /** Refresh the idle counts from Room + MediaStore (cheap: one count query each). */
    suspend fun refreshCounts() {
        if (isRunning()) return
        val indexed = runCatching { dao.count() }.getOrDefault(0)
        val total = runCatching {
            media.listMedia(MediaQuery(limit = 1, offset = 0)).total
        }.getOrDefault(0)
        _state.value = IndexingState.Idle(indexed, total)
    }

    /**
     * Start an index build in [scope]. Returns the launched job, or
     * null if a build is already running. Callers can [Job.join] it
     * to wait for completion.
     */
    fun start(scope: CoroutineScope): Job? {
        if (isRunning()) return null
        val launched = scope.launch {
            try {
                runIndexing()
            } catch (e: CancellationException) {
                val indexed = runCatching { dao.count() }.getOrDefault(0)
                val total = lastTotal
                _state.value = IndexingState.Cancelled(indexed, total)
                throw e
            } catch (e: Exception) {
                log("Indexing failed", e)
                val indexed = runCatching { dao.count() }.getOrDefault(0)
                _state.value = IndexingState.Failed(
                    e.message ?: "Indexing failed",
                    indexed,
                    lastTotal,
                )
            }
        }
        job = launched
        return launched
    }

    /** Cancel a running build. Committed progress is kept. */
    fun cancel() {
        job?.cancel()
        job = null
    }

    @Volatile
    private var lastTotal: Int = 0

    private suspend fun runIndexing() {
        val embedder = embedderProvider()
            ?: throw IllegalStateException("Search model is not downloaded yet")
        if (!media.accessState().granted) {
            throw IllegalStateException("Photo access is not granted")
        }

        // Drop embeddings from an older model version — vectors from a
        // different model are meaningless in this model's space.
        dao.deleteStaleModels(SearchModel.MODEL_VERSION)

        // Page through the whole library (100 at a time) to learn what
        // exists; prune embeddings for photos that no longer exist.
        val allItems = mutableListOf<MediaItem>()
        var offset = 0
        while (true) {
            coroutineContext.ensureActive()
            val page = media.listMedia(MediaQuery(limit = PAGE_SIZE, offset = offset))
            allItems += page.items
            lastTotal = page.total
            if (!page.hasMore || page.items.isEmpty()) break
            offset += page.items.size
        }
        val liveIds = allItems.map { it.id }.toSet()
        val indexedIds = dao.getAllMediaIds().toSet()
        val staleIds = indexedIds - liveIds
        if (staleIds.isNotEmpty()) {
            dao.deleteByMediaIds(staleIds.toList())
        }

        val toIndex = allItems.filter { it.id !in indexedIds }
        var indexed = dao.count()
        _state.value = IndexingState.Indexing(indexed, allItems.size)
        var skipped = 0

        for (batch in toIndex.chunked(BATCH_SIZE)) {
            coroutineContext.ensureActive()
            val entities = mutableListOf<MediaEmbeddingEntity>()
            for (item in batch) {
                coroutineContext.ensureActive()
                try {
                    val thumb = media.thumbnailBytes(item.id)
                        ?: throw IllegalStateException("No thumbnail for ${item.name}")
                    val vector = embedder.embedImage(thumb)
                    require(vector.size == SearchModel.EMBEDDING_DIM) {
                        "Embedder returned ${vector.size} dims, expected ${SearchModel.EMBEDDING_DIM}"
                    }
                    entities.add(
                        MediaEmbeddingEntity(
                            mediaId = item.id,
                            embedding = Similarity.toBytes(vector),
                            modelVersion = SearchModel.MODEL_VERSION,
                            indexedAt = clock(),
                            dateMs = item.dateTaken ?: item.dateAdded,
                            type = item.type,
                        ),
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // One bad photo must not fail the whole run.
                    log("Skipping photo ${item.id} (${item.name})", e)
                    skipped++
                }
            }
            if (entities.isNotEmpty()) {
                dao.upsertAll(entities)
                indexed += entities.size
            }
            _state.value = IndexingState.Indexing(indexed, allItems.size)
            // Yield between batches: keeps the UI responsive and spreads
            // the battery cost instead of hammering the CPU flat-out.
            delay(batchDelayMs)
        }

        _state.value = IndexingState.Completed(indexed, allItems.size, skipped)
    }

    companion object {
        private const val TAG = "SearchIndexer"

        /** Photos embedded per Room commit. */
        const val BATCH_SIZE = 25

        /** MediaStore page size while enumerating the library. */
        private const val PAGE_SIZE = 100
    }
}
