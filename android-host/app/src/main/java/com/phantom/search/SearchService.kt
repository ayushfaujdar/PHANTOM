package com.phantom.search

import com.phantom.database.MediaEmbeddingDao
import com.phantom.media.MediaQuery
import com.phantom.media.MediaRepository
import com.phantom.media.MediaType
import com.phantom.server.MediaItem

/** A text search request (from the dashboard). */
data class SearchQuery(
    val text: String,
    val fromMs: Long? = null,
    val toMs: Long? = null,
    val type: MediaType? = null,
    val limit: Int = 20,
)

/** One search hit: the media item plus its cosine similarity (0..1). */
data class SearchResult(val item: MediaItem, val score: Float)

/** Outcome of a search — the route maps these to HTTP responses. */
sealed interface SearchOutcome {
    /** Ranked results, plus index coverage for the dashboard. */
    data class Results(
        val results: List<SearchResult>,
        val indexedCount: Int,
        val totalCount: Int,
    ) : SearchOutcome

    /** The model has not been downloaded (or failed to load). */
    data object ModelNotReady : SearchOutcome

    /** The model is ready but no photos have been indexed yet. */
    data class IndexEmpty(val totalCount: Int) : SearchOutcome

    /** Photo access is not granted. */
    data object PermissionRequired : SearchOutcome

    /** Something else failed (inference error, …). */
    data class Failed(val message: String) : SearchOutcome
}

/** Snapshot of Smart Search readiness for the dashboard status bar. */
data class SearchStatus(
    val modelState: String, // "not_downloaded" | "downloading" | "ready" | "error"
    val modelDownloadProgress: Float?,
    val indexedCount: Int,
    val totalCount: Int,
    val indexingState: String, // "idle" | "indexing" | "completed" | "cancelled" | "failed"
    val indexingSkipped: Int,
    val modelVersion: String?,
    val error: String?,
)

/**
 * Semantic photo search over the on-device embedding index.
 *
 * The query text is embedded on the phone (never sent anywhere) and
 * compared against every stored embedding with a plain linear scan —
 * a few thousand photos × 512 floats is ~1M multiply-adds, trivially
 * fast, so no vector database is needed. Date/type filters come from
 * the denormalised columns on the embedding rows (no MediaStore access
 * at query time); only the top candidates are resolved to full media
 * metadata, and rows whose photo no longer exists are pruned on the
 * spot.
 *
 * The [modelStateProvider] and [indexingStateProvider] lambdas keep
 * this class free of Android dependencies so it is unit-testable on
 * the JVM; in production they read [ModelManager.state] and
 * [SearchIndexer.state].
 */
interface SearchService {
    suspend fun search(query: SearchQuery): SearchOutcome
    suspend fun status(): SearchStatus

    companion object {
        /** Fallback used when Smart Search is not wired up (reports model_not_ready). */
        val NOT_CONFIGURED: SearchService = object : SearchService {
            override suspend fun search(query: SearchQuery): SearchOutcome =
                SearchOutcome.ModelNotReady

            override suspend fun status(): SearchStatus = SearchStatus(
                modelState = "not_downloaded",
                modelDownloadProgress = null,
                indexedCount = 0,
                totalCount = 0,
                indexingState = "idle",
                indexingSkipped = 0,
                modelVersion = null,
                error = null,
            )
        }
    }
}

class RoomSearchService(
    private val dao: MediaEmbeddingDao,
    private val media: MediaRepository,
    private val embedderProvider: suspend () -> Embedder?,
    private val modelStateProvider: () -> ModelState = { ModelState.NotDownloaded },
    private val indexingStateProvider: () -> IndexingState = { IndexingState.Idle(0, 0) },
) : SearchService {

    override suspend fun search(query: SearchQuery): SearchOutcome {
        if (!media.accessState().granted) return SearchOutcome.PermissionRequired
        val embedder = embedderProvider() ?: return SearchOutcome.ModelNotReady
        val embeddings = dao.getAll()
        if (embeddings.isEmpty()) {
            val totalCount = runCatching {
                media.listMedia(MediaQuery(limit = 1, offset = 0)).total
            }.getOrDefault(0)
            return SearchOutcome.IndexEmpty(totalCount)
        }

        val queryVector = try {
            embedder.embedText(query.text)
        } catch (e: Exception) {
            return SearchOutcome.Failed(e.message ?: "Could not embed the query")
        }

        val scored = embeddings
            .filter { row ->
                (query.fromMs == null || row.dateMs >= query.fromMs) &&
                    (query.toMs == null || row.dateMs <= query.toMs) &&
                    (query.type == null || row.type == query.type.name.lowercase())
            }
            .map { row -> row to Similarity.dot(queryVector, Similarity.fromBytes(row.embedding)) }
            .sortedByDescending { it.second }

        // Resolve more candidates than needed: some rows may point at
        // photos deleted since indexing (pruned below as they are found).
        val results = mutableListOf<SearchResult>()
        for ((row, score) in scored) {
            if (results.size >= query.limit) break
            val item = media.getMedia(row.mediaId)
            if (item == null) {
                dao.deleteByMediaId(row.mediaId)
                continue
            }
            results.add(SearchResult(item, score))
        }

        val indexedCount = dao.count()
        val totalCount = runCatching {
            media.listMedia(MediaQuery(limit = 1, offset = 0)).total
        }.getOrDefault(indexedCount)
        return SearchOutcome.Results(results, indexedCount, totalCount)
    }

    override suspend fun status(): SearchStatus {
        val modelState = modelStateProvider()
        val indexingState = indexingStateProvider()
        val indexedCount = runCatching { dao.count() }.getOrDefault(0)
        val totalCount = runCatching {
            media.listMedia(MediaQuery(limit = 1, offset = 0)).total
        }.getOrDefault(0)
        val (modelStateName, progress, error) = when (modelState) {
            is ModelState.NotDownloaded -> Triple("not_downloaded", null, null)
            is ModelState.Downloading -> Triple("downloading", modelState.progress, null)
            is ModelState.Ready -> Triple("ready", null, null)
            is ModelState.Failed -> Triple("error", null, modelState.message)
        }
        val (indexingName, skipped) = when (indexingState) {
            is IndexingState.Idle -> "idle" to 0
            is IndexingState.Indexing -> "indexing" to 0
            is IndexingState.Completed -> "completed" to indexingState.skipped
            is IndexingState.Cancelled -> "cancelled" to 0
            is IndexingState.Failed -> "failed" to 0
        }
        val indexingError = (indexingState as? IndexingState.Failed)?.message
        return SearchStatus(
            modelState = modelStateName,
            modelDownloadProgress = progress,
            indexedCount = indexedCount,
            totalCount = totalCount,
            indexingState = indexingName,
            indexingSkipped = skipped,
            modelVersion = if (modelState is ModelState.Ready) SearchModel.MODEL_VERSION else null,
            error = error ?: indexingError,
        )
    }
}
