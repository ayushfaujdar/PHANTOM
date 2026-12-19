package com.phantom.server

import com.phantom.media.FakeMediaRepository
import com.phantom.media.MediaAccessState
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.call.body
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the Gallery routes (Phase 3). The real Ktor module
 * runs in-process with a [FakeMediaRepository] (5 items, two buckets),
 * so routing, auth gating, pagination, filters, thumbnails, streaming
 * (including HTTP ranges) and deletes are exercised without a device.
 */
class MediaRoutesTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun itemIds(body: String): List<Long> =
        json.parseToJsonElement(body).jsonObject["items"]!!.jsonArray
            .map { it.jsonObject["id"]!!.jsonPrimitive.long }

    // --- Listing, pagination, filters ---

    @Test
    fun `media list returns newest first with pagination`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val page1 = client.get("/api/v1/media?limit=2", authHeader(token))
        assertEquals(HttpStatusCode.OK, page1.status)
        val text1 = page1.bodyAsText()
        val body1 = json.parseToJsonElement(text1).jsonObject
        assertEquals(5, body1["total"]!!.jsonPrimitive.int)
        assertTrue(body1["hasMore"]!!.jsonPrimitive.boolean)
        assertFalse(body1["limitedAccess"]!!.jsonPrimitive.boolean)
        // Newest first: id 4 (30 Jan), id 2 (20 Jan).
        assertEquals(listOf(4L, 2L), itemIds(text1))

        val page2 = client.get("/api/v1/media?limit=2&offset=2", authHeader(token))
        assertEquals(listOf(5L, 1L), itemIds(page2.bodyAsText()))

        val page3 = client.get("/api/v1/media?limit=2&offset=4", authHeader(token))
        val text3 = page3.bodyAsText()
        val body3 = json.parseToJsonElement(text3).jsonObject
        assertEquals(listOf(3L), itemIds(text3))
        assertFalse(body3["hasMore"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `media list filters by type`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val images = client.get("/api/v1/media?type=image", authHeader(token))
        assertEquals(listOf(5L, 1L, 3L), itemIds(images.bodyAsText()))
        val videos = client.get("/api/v1/media?type=video", authHeader(token))
        assertEquals(listOf(4L, 2L), itemIds(videos.bodyAsText()))
    }

    @Test
    fun `media list rejects an unknown type`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.get("/api/v1/media?type=audio", authHeader(token))
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `media list filters by bucket`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.get("/api/v1/media?bucket=Screenshots", authHeader(token))
        assertEquals(listOf(5L, 3L), itemIds(response.bodyAsText()))
    }

    @Test
    fun `media list filters by date range`() = runTestApp { fixture ->
        val token = fixture.createToken()
        // Items 2 (20 Jan) and 5 (15 Jan, dateAdded) fall in the window.
        val response = client.get(
            "/api/v1/media?from=1700012000000&to=1700020000000",
            authHeader(token),
        )
        assertEquals(listOf(2L, 5L), itemIds(response.bodyAsText()))
    }

    @Test
    fun `media list searches by filename`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.get("/api/v1/media?q=RECEIPT", authHeader(token))
        assertEquals(listOf(3L), itemIds(response.bodyAsText()))
    }

    @Test
    fun `media list sorts largest first`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.get("/api/v1/media?sort=largest", authHeader(token))
        assertEquals(listOf(4L, 2L, 1L, 5L, 3L), itemIds(response.bodyAsText()))
    }

    @Test
    fun `media list sorts oldest first`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.get("/api/v1/media?sort=oldest", authHeader(token))
        assertEquals(listOf(3L, 1L, 5L, 2L, 4L), itemIds(response.bodyAsText()))
    }

    @Test
    fun `media list clamps limit to 100`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.get("/api/v1/media?limit=500", authHeader(token))
        assertEquals(HttpStatusCode.OK, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals(5, body["total"]!!.jsonPrimitive.int)
    }

    @Test
    fun `buckets endpoint lists albums with counts`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.get("/api/v1/media/buckets", authHeader(token))
        assertEquals(HttpStatusCode.OK, response.status)
        val buckets = json.parseToJsonElement(response.bodyAsText())
            .jsonObject["buckets"]!!.jsonArray
        val byName = buckets.associate {
            it.jsonObject["name"]!!.jsonPrimitive.content to
                it.jsonObject["count"]!!.jsonPrimitive.int
        }
        assertEquals(mapOf("Camera" to 3, "Screenshots" to 2), byName)
    }

    @Test
    fun `single media item returns metadata`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.get("/api/v1/media/2", authHeader(token))
        assertEquals(HttpStatusCode.OK, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("VID_birthday.mp4", body["name"]!!.jsonPrimitive.content)
        assertEquals("video", body["type"]!!.jsonPrimitive.content)
        assertEquals(30_000L, body["durationMs"]!!.jsonPrimitive.long)
    }

    @Test
    fun `unknown media id returns 404`() = runTestApp { fixture ->
        val token = fixture.createToken()
        assertEquals(
            HttpStatusCode.NotFound,
            client.get("/api/v1/media/999", authHeader(token)).status,
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            client.get("/api/v1/media/not-a-number", authHeader(token)).status,
        )
    }

    // --- Auth gating ---

    @Test
    fun `media endpoints return 401 without a token`() = runTestApp {
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/media").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/media/buckets").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/media/1").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/media/1/thumb").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/media/1/stream").status)
        assertEquals(HttpStatusCode.Unauthorized, client.delete("/api/v1/media/1").status)
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.post("/api/v1/media/1/view-token").status,
        )
    }

    @Test
    fun `media list returns 403 when photo access is denied`() = runTestApp { fixture ->
        fixture.media.access = MediaAccessState(
            imagesAllowed = false,
            videosAllowed = false,
            limited = false,
        )
        val token = fixture.createToken()
        val response = client.get("/api/v1/media", authHeader(token))
        assertEquals(HttpStatusCode.Forbidden, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("permission_required", body["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun `limited access is reported in the list response`() = runTestApp { fixture ->
        fixture.media.access = MediaAccessState(
            imagesAllowed = true,
            videosAllowed = true,
            limited = true,
        )
        val token = fixture.createToken()
        val response = client.get("/api/v1/media", authHeader(token))
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertTrue(body["limitedAccess"]!!.jsonPrimitive.boolean)
    }

    // --- Thumbnails and streaming ---

    @Test
    fun `thumbnail returns jpeg bytes`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.get("/api/v1/media/1/thumb", authHeader(token))
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(ContentType.Image.JPEG, response.contentType())
        assertTrue(response.body<ByteArray>().isNotEmpty())
        assertEquals(
            HttpStatusCode.NotFound,
            client.get("/api/v1/media/999/thumb", authHeader(token)).status,
        )
    }

    @Test
    fun `stream returns full bytes with content type`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.get("/api/v1/media/1/stream", authHeader(token))
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(ContentType.Image.JPEG, response.contentType())
        assertEquals("bytes", response.headers[HttpHeaders.AcceptRanges])
        assertArrayEquals(
            FakeMediaRepository.contentFor(100),
            response.body<ByteArray>(),
        )
        assertEquals(
            HttpStatusCode.NotFound,
            client.get("/api/v1/media/999/stream", authHeader(token)).status,
        )
    }

    @Test
    fun `stream honours range requests`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.get("/api/v1/media/1/stream") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Range, "bytes=10-19")
        }
        assertEquals(HttpStatusCode.PartialContent, response.status)
        assertEquals("bytes 10-19/100", response.headers[HttpHeaders.ContentRange])
        assertEquals("10", response.headers[HttpHeaders.ContentLength])
        assertArrayEquals(
            FakeMediaRepository.contentFor(100).copyOfRange(10, 20),
            response.body<ByteArray>(),
        )
    }

    @Test
    fun `stream honours open-ended and suffix ranges`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val open = client.get("/api/v1/media/1/stream") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Range, "bytes=90-")
        }
        assertEquals(HttpStatusCode.PartialContent, open.status)
        assertEquals("bytes 90-99/100", open.headers[HttpHeaders.ContentRange])
        assertEquals(10, open.body<ByteArray>().size)

        val suffix = client.get("/api/v1/media/1/stream") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Range, "bytes=-5")
        }
        assertEquals(HttpStatusCode.PartialContent, suffix.status)
        assertEquals("bytes 95-99/100", suffix.headers[HttpHeaders.ContentRange])
        assertArrayEquals(
            FakeMediaRepository.contentFor(100).copyOfRange(95, 100),
            suffix.body<ByteArray>(),
        )
    }

    @Test
    fun `stream rejects an unsatisfiable range with 416`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.get("/api/v1/media/1/stream") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Range, "bytes=100-200")
        }
        assertEquals(HttpStatusCode.RequestedRangeNotSatisfiable, response.status)
        assertEquals("bytes */100", response.headers[HttpHeaders.ContentRange])
    }

    @Test
    fun `stream download flag sets attachment disposition`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val download = client.get("/api/v1/media/1/stream?download=1", authHeader(token))
        val disposition = download.headers[HttpHeaders.ContentDisposition]!!
        assertTrue(disposition.startsWith("attachment"))
        assertTrue(disposition.contains("IMG_beach.jpg"))

        val inline = client.get("/api/v1/media/1/stream", authHeader(token))
        assertTrue(
            inline.headers[HttpHeaders.ContentDisposition]!!.startsWith("inline"),
        )
    }

    // --- Deletes ---

    @Test
    fun `delete removes the item`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.delete("/api/v1/media/3", authHeader(token))
        assertEquals(HttpStatusCode.OK, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertTrue(body["deleted"]!!.jsonPrimitive.boolean)
        assertFalse(body["needsConfirmation"]!!.jsonPrimitive.boolean)
        assertEquals(
            HttpStatusCode.NotFound,
            client.get("/api/v1/media/3", authHeader(token)).status,
        )
    }

    @Test
    fun `delete of unknown id returns 404`() = runTestApp { fixture ->
        val token = fixture.createToken()
        assertEquals(
            HttpStatusCode.NotFound,
            client.delete("/api/v1/media/999", authHeader(token)).status,
        )
    }

    @Test
    fun `delete needing confirmation reports it honestly`() = runTestApp { fixture ->
        fixture.media.refuseDeleteIds = setOf(2L)
        val token = fixture.createToken()
        val response = client.delete("/api/v1/media/2", authHeader(token))
        assertEquals(HttpStatusCode.OK, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertFalse(body["deleted"]!!.jsonPrimitive.boolean)
        assertTrue(body["needsConfirmation"]!!.jsonPrimitive.boolean)
        assertTrue(body["message"]!!.jsonPrimitive.content.isNotBlank())
        // The item is still there.
        assertEquals(
            HttpStatusCode.OK,
            client.get("/api/v1/media/2", authHeader(token)).status,
        )
    }

    // --- View tokens ---

    @Test
    fun `view token unlocks one stream without a bearer token`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val created = client.post("/api/v1/media/1/view-token", authHeader(token))
        assertEquals(HttpStatusCode.OK, created.status)
        val body = json.parseToJsonElement(created.bodyAsText()).jsonObject
        val viewToken = body["token"]!!.jsonPrimitive.content
        assertTrue(viewToken.startsWith(ViewTokenService.TOKEN_PREFIX))
        assertEquals("media:1", body["resource"]!!.jsonPrimitive.content)

        // No Bearer token — the view token alone opens the stream.
        val stream = client.get("/api/v1/media/1/stream?t=$viewToken")
        assertEquals(HttpStatusCode.OK, stream.status)
        assertArrayEquals(
            FakeMediaRepository.contentFor(100),
            stream.body<ByteArray>(),
        )
        // And the thumbnail of the same item.
        val thumb = client.get("/api/v1/media/1/thumb?t=$viewToken")
        assertEquals(HttpStatusCode.OK, thumb.status)
    }

    @Test
    fun `view token does not unlock another item`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val created = client.post("/api/v1/media/1/view-token", authHeader(token))
        val viewToken = json.parseToJsonElement(created.bodyAsText())
            .jsonObject["token"]!!.jsonPrimitive.content
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.get("/api/v1/media/2/stream?t=$viewToken").status,
        )
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.get("/api/v1/media?t=$viewToken").status,
        )
    }

    @Test
    fun `expired view token is rejected`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val created = client.post("/api/v1/media/1/view-token", authHeader(token))
        val viewToken = json.parseToJsonElement(created.bodyAsText())
            .jsonObject["token"]!!.jsonPrimitive.content
        fixture.clock.advance(ViewTokenService.DEFAULT_TTL_MILLIS + 1_000)
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.get("/api/v1/media/1/stream?t=$viewToken").status,
        )
    }

    @Test
    fun `view token for unknown media returns 404`() = runTestApp { fixture ->
        val token = fixture.createToken()
        assertEquals(
            HttpStatusCode.NotFound,
            client.post("/api/v1/media/999/view-token", authHeader(token)).status,
        )
    }
}
