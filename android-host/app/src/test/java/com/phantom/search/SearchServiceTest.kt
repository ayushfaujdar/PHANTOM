package com.phantom.search

import com.phantom.database.MediaEmbeddingEntity
import com.phantom.media.FakeMediaRepository
import com.phantom.media.MediaAccessState
import com.phantom.media.MediaType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for [RoomSearchService]: cosine ranking, date/type
 * filters, the model_not_ready / index_empty states, stale-row pruning
 * and the status snapshot. The embedder and the DAO are fakes; the
 * media repository is the shared [FakeMediaRepository] (5 items).
 */
class SearchServiceTest {

    private fun seedDao(dao: FakeMediaEmbeddingDao) = runBlocking {
        // Vectors: id 1 beach-like, id 2 birthday-like, id 3 receipt-like,
        // id 4 mixed, id 5 receipt-like. dateMs/type mirror the fake items.
        dao.upsertAll(
            listOf(
                embedding(1, vector(1f, 0.1f, 0f), 1_700_010_000_000L, "image"),
                embedding(2, vector(0.1f, 1f, 0f), 1_700_020_000_000L, "video"),
                embedding(3, vector(0f, 0.1f, 1f), 1_700_005_000_000L, "image"),
                embedding(4, vector(0.5f, 0.5f, 0f), 1_700_030_000_000L, "video"),
                embedding(5, vector(0f, 0f, 1f), 1_700_015_000_000L, "image"),
            ),
        )
    }

    private fun embedding(
        mediaId: Long,
        vector: FloatArray,
        dateMs: Long,
        type: String,
    ) = MediaEmbeddingEntity(
        mediaId = mediaId,
        embedding = Similarity.toBytes(vector),
        modelVersion = SearchModel.MODEL_VERSION,
        indexedAt = 1_700_000_000_000L,
        dateMs = dateMs,
        type = type,
    )

    private fun service(
        dao: FakeMediaEmbeddingDao = FakeMediaEmbeddingDao(),
        media: FakeMediaRepository = FakeMediaRepository(),
        embedder: Embedder? = FakeEmbedder(
            textVectors = mapOf(
                "beach" to unitVector(512, 0),
                "birthday" to unitVector(512, 1),
            ),
        ),
        modelState: ModelState = ModelState.Ready,
        indexingState: IndexingState = IndexingState.Completed(5, 5, 0),
    ) = RoomSearchService(
        dao = dao,
        media = media,
        embedderProvider = { embedder },
        modelStateProvider = { modelState },
        indexingStateProvider = { indexingState },
    )

    @Test
    fun `search ranks by cosine similarity, best first`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        seedDao(dao)
        val outcome = service(dao).search(SearchQuery(text = "beach"))
        val results = outcome as SearchOutcome.Results
        // id 1 (0.995), id 4 (0.707), id 2 (0.0995), then the two 0.0s.
        assertEquals(listOf(1L, 4L, 2L, 3L, 5L), results.results.map { it.item.id })
        assertTrue(results.results[0].score > results.results[1].score)
        assertTrue(results.results[1].score > results.results[2].score)
        assertEquals(5, results.indexedCount)
        assertEquals(5, results.totalCount)
    }

    @Test
    fun `search respects the limit`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        seedDao(dao)
        val outcome = service(dao).search(SearchQuery(text = "beach", limit = 2))
        val results = outcome as SearchOutcome.Results
        assertEquals(listOf(1L, 4L), results.results.map { it.item.id })
    }

    @Test
    fun `search filters by date range`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        seedDao(dao)
        // Window excludes id 1 (10 Jan) and id 3 (5 Jan).
        val outcome = service(dao).search(
            SearchQuery(
                text = "beach",
                fromMs = 1_700_012_000_000L,
                toMs = 1_700_040_000_000L,
            ),
        )
        val results = outcome as SearchOutcome.Results
        assertEquals(listOf(4L, 2L, 5L), results.results.map { it.item.id })
    }

    @Test
    fun `search filters by type`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        seedDao(dao)
        val outcome = service(dao).search(
            SearchQuery(text = "beach", type = MediaType.VIDEO),
        )
        val results = outcome as SearchOutcome.Results
        assertEquals(listOf(4L, 2L), results.results.map { it.item.id })
    }

    @Test
    fun `search combines text scores with date and type filters`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        seedDao(dao)
        // "birthday" ranks id 2 first, but the date window excludes it
        // and the type filter excludes id 1 — only id 4 remains.
        val outcome = service(dao).search(
            SearchQuery(
                text = "birthday",
                fromMs = 1_700_025_000_000L,
                type = MediaType.VIDEO,
            ),
        )
        val results = outcome as SearchOutcome.Results
        assertEquals(listOf(4L), results.results.map { it.item.id })
    }

    @Test
    fun `search returns model_not_ready when no embedder is available`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        seedDao(dao)
        val outcome = service(dao, embedder = null)
            .search(SearchQuery(text = "beach"))
        assertEquals(SearchOutcome.ModelNotReady, outcome)
    }

    @Test
    fun `search returns index_empty when nothing is indexed`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        val outcome = service(dao).search(SearchQuery(text = "beach"))
        assertEquals(SearchOutcome.IndexEmpty(totalCount = 5), outcome)
    }

    @Test
    fun `search returns permission_required when photo access is denied`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        seedDao(dao)
        val media = FakeMediaRepository(
            access = MediaAccessState(
                imagesAllowed = false,
                videosAllowed = false,
                limited = false,
            ),
        )
        val outcome = service(dao, media).search(SearchQuery(text = "beach"))
        assertEquals(SearchOutcome.PermissionRequired, outcome)
    }

    @Test
    fun `search prunes embeddings whose photo no longer exists`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        seedDao(dao)
        // A row for a deleted photo (id 999) with the highest score.
        dao.upsert(
            embedding(999, unitVector(512, 0), 1_700_010_000_000L, "image"),
        )
        val outcome = service(dao).search(SearchQuery(text = "beach"))
        val results = outcome as SearchOutcome.Results
        assertTrue(results.results.none { it.item.id == 999L })
        assertEquals(1L, results.results.first().item.id)
        // The stale row was deleted from the index.
        assertEquals(null, dao.getByMediaId(999))
        assertEquals(5, dao.count())
    }

    @Test
    fun `status reports model indexing and coverage`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        seedDao(dao)
        val status = service(dao).status()
        assertEquals("ready", status.modelState)
        assertEquals(5, status.indexedCount)
        assertEquals(5, status.totalCount)
        assertEquals("completed", status.indexingState)
        assertEquals(SearchModel.MODEL_VERSION, status.modelVersion)
        assertEquals(null, status.error)
    }

    @Test
    fun `status reports a model error`() = runBlocking {
        val dao = FakeMediaEmbeddingDao()
        val status = service(
            dao,
            modelState = ModelState.Failed("Download failed: HTTP 500"),
            indexingState = IndexingState.Idle(0, 5),
        ).status()
        assertEquals("error", status.modelState)
        assertEquals("Download failed: HTTP 500", status.error)
        assertEquals(0, status.indexedCount)
        assertEquals(5, status.totalCount)
    }
}
