package com.phantom.server

import com.phantom.media.MediaType
import com.phantom.search.SearchOutcome
import com.phantom.search.SearchResult
import com.phantom.search.SearchStatus
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the Smart Search routes (Phase 4). The real Ktor
 * module runs in-process with a [com.phantom.search.FakeSearchService],
 * so routing, auth gating, parameter parsing and outcome mapping are
 * exercised without a device.
 */
class SearchRoutesTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `search returns ranked results with scores and coverage`() = runTestApp { fixture ->
        val token = fixture.createToken()
        fixture.search.outcome = SearchOutcome.Results(
            results = listOf(
                SearchResult(
                    item = fixture.media.getMedia(1)!!,
                    score = 0.87f,
                ),
                SearchResult(
                    item = fixture.media.getMedia(4)!!,
                    score = 0.62f,
                ),
            ),
            indexedCount = 4,
            totalCount = 5,
        )
        val response = client.get(
            "/api/v1/media/search?q=beach&from=1700010000000&to=1700030000000" +
                "&type=image&limit=10",
            authHeader(token),
        )
        assertEquals(HttpStatusCode.OK, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals(4, body["indexedCount"]!!.jsonPrimitive.int)
        assertEquals(5, body["totalCount"]!!.jsonPrimitive.int)
        val results = body["results"]!!.jsonArray
        assertEquals(2, results.size)
        assertEquals(1L, results[0].jsonObject["item"]!!.jsonObject["id"]!!.jsonPrimitive.content.toLong())
        assertEquals(0.87, results[0].jsonObject["score"]!!.jsonPrimitive.double, 0.001)
        assertEquals(4L, results[1].jsonObject["item"]!!.jsonObject["id"]!!.jsonPrimitive.content.toLong())

        // The query parameters reached the service intact.
        val query = fixture.search.lastQuery!!
        assertEquals("beach", query.text)
        assertEquals(1_700_010_000_000L, query.fromMs)
        assertEquals(1_700_030_000_000L, query.toMs)
        assertEquals(MediaType.IMAGE, query.type)
        assertEquals(10, query.limit)
    }

    @Test
    fun `search defaults type to all and limit to 20`() = runTestApp { fixture ->
        val token = fixture.createToken()
        fixture.search.outcome = SearchOutcome.Results(emptyList(), 0, 5)
        val response = client.get("/api/v1/media/search?q=beach", authHeader(token))
        assertEquals(HttpStatusCode.OK, response.status)
        val query = fixture.search.lastQuery!!
        assertEquals(null, query.type)
        assertEquals(20, query.limit)
        assertEquals(null, query.fromMs)
        assertEquals(null, query.toMs)
    }

    @Test
    fun `search requires a query`() = runTestApp { fixture ->
        val token = fixture.createToken()
        assertEquals(
            HttpStatusCode.BadRequest,
            client.get("/api/v1/media/search", authHeader(token)).status,
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            client.get("/api/v1/media/search?q=++", authHeader(token)).status,
        )
    }

    @Test
    fun `search rejects an unknown type`() = runTestApp { fixture ->
        val token = fixture.createToken()
        assertEquals(
            HttpStatusCode.BadRequest,
            client.get("/api/v1/media/search?q=beach&type=audio", authHeader(token)).status,
        )
    }

    @Test
    fun `search reports model_not_ready with 409`() = runTestApp { fixture ->
        val token = fixture.createToken()
        fixture.search.outcome = SearchOutcome.ModelNotReady
        val response = client.get("/api/v1/media/search?q=beach", authHeader(token))
        assertEquals(HttpStatusCode.Conflict, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("model_not_ready", body["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun `search reports an empty index with 200 and indexEmpty`() = runTestApp { fixture ->
        val token = fixture.createToken()
        fixture.search.outcome = SearchOutcome.IndexEmpty(totalCount = 5)
        val response = client.get("/api/v1/media/search?q=beach", authHeader(token))
        assertEquals(HttpStatusCode.OK, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertTrue(body["indexEmpty"]!!.jsonPrimitive.boolean)
        assertEquals(0, body["indexedCount"]!!.jsonPrimitive.int)
        assertEquals(5, body["totalCount"]!!.jsonPrimitive.int)
        assertEquals(0, body["results"]!!.jsonArray.size)
    }

    @Test
    fun `search reports permission_required with 403`() = runTestApp { fixture ->
        val token = fixture.createToken()
        fixture.search.outcome = SearchOutcome.PermissionRequired
        val response = client.get("/api/v1/media/search?q=beach", authHeader(token))
        assertEquals(HttpStatusCode.Forbidden, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("permission_required", body["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun `search endpoints return 401 without a token`() = runTestApp {
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.get("/api/v1/media/search?q=beach").status,
        )
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.get("/api/v1/search/status").status,
        )
    }

    @Test
    fun `media search route wins over the media id route`() = runTestApp { fixture ->
        val token = fixture.createToken()
        fixture.search.outcome = SearchOutcome.Results(emptyList(), 0, 5)
        // "/media/search" must reach the search route, not /media/{id}
        // with id="search" (which would be a 400 for a non-number id).
        assertEquals(
            HttpStatusCode.OK,
            client.get("/api/v1/media/search?q=beach", authHeader(token)).status,
        )
        // And a numeric id still reaches the item route.
        val item = client.get("/api/v1/media/2", authHeader(token))
        assertEquals(HttpStatusCode.OK, item.status)
        val body = json.parseToJsonElement(item.bodyAsText()).jsonObject
        assertEquals("VID_birthday.mp4", body["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `status endpoint reports model and index state`() = runTestApp { fixture ->
        val token = fixture.createToken()
        fixture.search.status = SearchStatus(
            modelState = "downloading",
            modelDownloadProgress = 0.42f,
            indexedCount = 120,
            totalCount = 500,
            indexingState = "indexing",
            indexingSkipped = 0,
            modelVersion = null,
            error = null,
        )
        val response = client.get("/api/v1/search/status", authHeader(token))
        assertEquals(HttpStatusCode.OK, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("downloading", body["modelState"]!!.jsonPrimitive.content)
        assertEquals(0.42, body["modelDownloadProgress"]!!.jsonPrimitive.double, 0.001)
        assertEquals(120, body["indexedCount"]!!.jsonPrimitive.int)
        assertEquals(500, body["totalCount"]!!.jsonPrimitive.int)
        assertEquals("indexing", body["indexingState"]!!.jsonPrimitive.content)
    }
}
