package com.phantom.search

import com.phantom.database.MediaEmbeddingDao
import com.phantom.database.MediaEmbeddingEntity

/** In-memory [MediaEmbeddingDao] for JVM unit tests. */
class FakeMediaEmbeddingDao : MediaEmbeddingDao {
    val store = mutableMapOf<Long, MediaEmbeddingEntity>()

    override suspend fun upsert(embedding: MediaEmbeddingEntity) {
        store[embedding.mediaId] = embedding
    }

    override suspend fun upsertAll(embeddings: List<MediaEmbeddingEntity>) {
        embeddings.forEach { store[it.mediaId] = it }
    }

    override suspend fun getByMediaId(mediaId: Long): MediaEmbeddingEntity? =
        store[mediaId]

    override suspend fun getAll(): List<MediaEmbeddingEntity> =
        store.values.toList()

    override suspend fun getAllMediaIds(): List<Long> = store.keys.toList()

    override suspend fun count(): Int = store.size

    override suspend fun deleteByMediaId(mediaId: Long) {
        store.remove(mediaId)
    }

    override suspend fun deleteByMediaIds(mediaIds: List<Long>) {
        mediaIds.forEach { store.remove(it) }
    }

    override suspend fun deleteStaleModels(modelVersion: String) {
        store.entries.removeIf { it.value.modelVersion != modelVersion }
    }

    override suspend fun deleteAll() {
        store.clear()
    }
}

/** An [Embedder] that returns preset vectors, for JVM unit tests. */
class FakeEmbedder(
    private val textVectors: Map<String, FloatArray> = emptyMap(),
    private val imageVector: (ByteArray) -> FloatArray = { unitVector(512, 0) },
) : Embedder {
    override val embeddingDim: Int = 512
    var textCalls: Int = 0
        private set
    var imageCalls: Int = 0
        private set

    override suspend fun embedImage(jpegBytes: ByteArray): FloatArray {
        imageCalls++
        return imageVector(jpegBytes)
    }

    override suspend fun embedText(text: String): FloatArray {
        textCalls++
        return textVectors[text] ?: unitVector(512, 511)
    }
}

/** A [SearchService] with scripted outcomes, for the Ktor route tests. */
class FakeSearchService(
    var outcome: SearchOutcome = SearchOutcome.ModelNotReady,
    var status: SearchStatus = SearchStatus(
        modelState = "not_downloaded",
        modelDownloadProgress = null,
        indexedCount = 0,
        totalCount = 0,
        indexingState = "idle",
        indexingSkipped = 0,
        modelVersion = null,
        error = null,
    ),
) : SearchService {
    var lastQuery: SearchQuery? = null
        private set

    override suspend fun search(query: SearchQuery): SearchOutcome {
        lastQuery = query
        return outcome
    }

    override suspend fun status(): SearchStatus = status
}

/** A unit vector with 1.0 at [index], 0.0 elsewhere. */
fun unitVector(dim: Int, index: Int): FloatArray =
    FloatArray(dim) { if (it == index) 1f else 0f }

/** A normalised vector with the given leading components (rest 0). */
fun vector(vararg components: Float): FloatArray {
    val out = FloatArray(512)
    components.forEachIndexed { i, v -> out[i] = v }
    return Similarity.normalize(out)
}
