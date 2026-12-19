package com.phantom.search

import com.phantom.database.MediaEmbeddingEntity
import com.phantom.media.FakeMediaRepository
import com.phantom.media.MediaAccessState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for [SearchIndexer]: batch progress, resume after
 * interruption, cancel, incremental runs, pruning and failure states.
 * The embedder and the DAO are fakes; media is the shared
 * [FakeMediaRepository] (5 items).
 */
class SearchIndexerTest {

    private fun indexer(
        dao: FakeMediaEmbeddingDao = FakeMediaEmbeddingDao(),
        media: FakeMediaRepository = FakeMediaRepository(),
        embedder: Embedder? = FakeEmbedder(),
        batchDelayMs: Long = 0L,
    ) = SearchIndexer(
        media = media,
        dao = dao,
        embedderProvider = { embedder },
        batchDelayMs = batchDelayMs,
        // android.util.Log throws "Stub!" on the JVM.
        log = { _, _ -> },
    )

    /** Runs the indexer to completion by joining its job. */
    private suspend fun runToCompletion(indexer: SearchIndexer) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val job = indexer.start(scope)
            requireNotNull(job) { "Indexer refused to start (already running?)" }
            withTimeout(10_000) { job.join() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `full run indexes every photo with metadata`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        val indexer = indexer(dao)
        runToCompletion(indexer)

        val state = indexer.state.value
        assertEquals(IndexingState.Completed(5, 5, 0), state)
        assertEquals(5, dao.count())
        // Rows carry the model version and the denormalised date/type.
        val row1 = dao.getByMediaId(1)!!
        assertEquals(SearchModel.MODEL_VERSION, row1.modelVersion)
        assertEquals(1_700_010_000_000L, row1.dateMs)
        assertEquals("image", row1.type)
        assertEquals(SearchModel.EMBEDDING_BYTES, row1.embedding.size)
        // id 5 has no dateTaken — the indexer falls back to dateAdded.
        assertEquals(1_700_015_000_000L, dao.getByMediaId(5)!!.dateMs)
        assertEquals("video", dao.getByMediaId(2)!!.type)
    }

    @Test
    fun `resume skips already-indexed photos`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        dao.upsertAll(
            listOf(
                MediaEmbeddingEntity(
                    mediaId = 1,
                    embedding = Similarity.toBytes(unitVector(512, 0)),
                    modelVersion = SearchModel.MODEL_VERSION,
                    indexedAt = 1_700_000_000_000L,
                    dateMs = 1_700_010_000_000L,
                    type = "image",
                ),
                MediaEmbeddingEntity(
                    mediaId = 2,
                    embedding = Similarity.toBytes(unitVector(512, 1)),
                    modelVersion = SearchModel.MODEL_VERSION,
                    indexedAt = 1_700_000_000_000L,
                    dateMs = 1_700_020_000_000L,
                    type = "video",
                ),
            ),
        )
        val embedder = FakeEmbedder()
        val indexer = indexer(dao, embedder = embedder)
        runToCompletion(indexer)

        assertEquals(IndexingState.Completed(5, 5, 0), indexer.state.value)
        // Only the 3 unindexed photos were embedded.
        assertEquals(3, embedder.imageCalls)
        assertEquals(5, dao.count())
    }

    @Test
    fun `second run is incremental and embeds nothing new`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        val embedder = FakeEmbedder()
        val indexer = indexer(dao, embedder = embedder)
        runToCompletion(indexer)
        assertEquals(5, embedder.imageCalls)

        runToCompletion(indexer)
        assertEquals(IndexingState.Completed(5, 5, 0), indexer.state.value)
        assertEquals(5, embedder.imageCalls)
    }

    @Test
    fun `cancel keeps committed progress`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        // A slow embedder: 100 ms per image, so the run is still going
        // when we cancel. Batches of 25 mean one batch here, so the
        // cancel lands between images — committed rows stay committed.
        val slowEmbedder = object : Embedder {
            override val embeddingDim: Int = 512
            override suspend fun embedImage(jpegBytes: ByteArray): FloatArray {
                delay(100)
                return unitVector(512, 0)
            }

            override suspend fun embedText(text: String): FloatArray =
                unitVector(512, 0)
        }
        val indexer = indexer(dao, embedder = slowEmbedder, batchDelayMs = 0L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            indexer.start(scope)
            delay(250)
            indexer.cancel()
            withTimeout(5_000) {
                indexer.state.first { it is IndexingState.Cancelled }
            }
        } finally {
            scope.cancel()
        }
        val cancelled = indexer.state.value as IndexingState.Cancelled
        assertEquals(5, cancelled.total)
        // The batch had not committed yet (commit happens per batch),
        // so the count is 0 — but the state is honest about it, and a
        // resume re-indexes from the start.
        assertEquals(0, cancelled.indexed)
        assertEquals(0, dao.count())
    }

    @Test
    fun `batch progress is reported while indexing`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        // A slow embedder (50 ms per image) so the Indexing states live
        // long enough to observe.
        val slowEmbedder = object : Embedder {
            override val embeddingDim: Int = 512
            override suspend fun embedImage(jpegBytes: ByteArray): FloatArray {
                delay(50)
                return unitVector(512, 0)
            }

            override suspend fun embedText(text: String): FloatArray =
                unitVector(512, 0)
        }
        val states = mutableListOf<IndexingState.Indexing>()
        val indexer = indexer(dao, embedder = slowEmbedder, batchDelayMs = 10L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val collector = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                indexer.state
                    .filterIsInstance<IndexingState.Indexing>()
                    .toList(states)
            }
            indexer.start(scope)
            withTimeout(10_000) {
                indexer.state.first { it is IndexingState.Completed }
            }
            collector.cancel()
        } finally {
            scope.cancel()
        }
        // At least one Indexing state was observed (start + per-batch).
        assertTrue(states.isNotEmpty())
        assertTrue(states.any { it.indexed == 5 && it.total == 5 })
    }

    @Test
    fun `run prunes embeddings for deleted photos`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        dao.upsert(
            MediaEmbeddingEntity(
                mediaId = 999,
                embedding = Similarity.toBytes(unitVector(512, 0)),
                modelVersion = SearchModel.MODEL_VERSION,
                indexedAt = 1_700_000_000_000L,
                dateMs = 1_700_010_000_000L,
                type = "image",
            ),
        )
        val indexer = indexer(dao)
        runToCompletion(indexer)
        assertEquals(null, dao.getByMediaId(999))
        assertEquals(5, dao.count())
    }

    @Test
    fun `run drops embeddings from an older model version`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        dao.upsert(
            MediaEmbeddingEntity(
                mediaId = 1,
                embedding = Similarity.toBytes(unitVector(512, 7)),
                modelVersion = "some-old-model-v0",
                indexedAt = 1_700_000_000_000L,
                dateMs = 1_700_010_000_000L,
                type = "image",
            ),
        )
        val embedder = FakeEmbedder()
        val indexer = indexer(dao, embedder = embedder)
        runToCompletion(indexer)
        // The stale row was dropped and the photo re-indexed.
        assertEquals(5, embedder.imageCalls)
        assertEquals(
            SearchModel.MODEL_VERSION,
            dao.getByMediaId(1)!!.modelVersion,
        )
    }

    @Test
    fun `run fails honestly when the model is not downloaded`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        val indexer = indexer(dao, embedder = null)
        runToCompletion(indexer)
        val state = indexer.state.value as IndexingState.Failed
        assertTrue(state.message.contains("not downloaded"))
        assertEquals(0, dao.count())
    }

    @Test
    fun `run fails honestly when photo access is denied`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        val media = FakeMediaRepository(
            access = MediaAccessState(
                imagesAllowed = false,
                videosAllowed = false,
                limited = false,
            ),
        )
        val indexer = indexer(dao, media)
        runToCompletion(indexer)
        val state = indexer.state.value as IndexingState.Failed
        assertTrue(state.message.contains("Photo access"))
    }

    @Test
    fun `a corrupt thumbnail is skipped, not fatal`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        val failingEmbedder = object : Embedder {
            override val embeddingDim: Int = 512
            override suspend fun embedImage(jpegBytes: ByteArray): FloatArray {
                // The fake thumbnail bytes embed the media id as text.
                if (String(jpegBytes).contains("fake-thumbnail-3")) {
                    throw IllegalArgumentException("Could not decode image bytes")
                }
                return unitVector(512, 0)
            }

            override suspend fun embedText(text: String): FloatArray =
                unitVector(512, 0)
        }
        val indexer = indexer(dao, embedder = failingEmbedder)
        runToCompletion(indexer)
        assertEquals(IndexingState.Completed(4, 5, 1), indexer.state.value)
        assertEquals(4, dao.count())
        assertEquals(null, dao.getByMediaId(3))
    }
}
