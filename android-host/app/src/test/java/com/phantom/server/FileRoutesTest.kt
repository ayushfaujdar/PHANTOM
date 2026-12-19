package com.phantom.server

import io.ktor.client.request.delete
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.call.body
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the File Manager routes (Phase 3). The real Ktor
 * module runs in-process with a [com.phantom.files.FakeFileRepository]
 * (root 1 "Downloads" with sub/, a.pdf, b.txt; root 2 "Documents"
 * empty), so routing, auth gating, path-traversal rejection, downloads
 * (including ranges), multipart uploads, mkdir/rename/delete and
 * view tokens are exercised without a device.
 */
class FileRoutesTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun entryNames(body: String): List<String> =
        json.parseToJsonElement(body).jsonObject["items"]!!.jsonArray
            .map { it.jsonObject["name"]!!.jsonPrimitive.content }

    private fun entryTypes(body: String): List<String> =
        json.parseToJsonElement(body).jsonObject["items"]!!.jsonArray
            .map { it.jsonObject["type"]!!.jsonPrimitive.content }

    // --- Roots and listing ---

    @Test
    fun `roots endpoint lists granted folders`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.get("/api/v1/files/roots", authHeader(token))
        assertEquals(HttpStatusCode.OK, response.status)
        val roots = json.parseToJsonElement(response.bodyAsText())
            .jsonObject["roots"]!!.jsonArray
        assertEquals(2, roots.size)
        assertEquals(
            "Downloads",
            roots[0].jsonObject["displayName"]!!.jsonPrimitive.content,
        )
        assertEquals(1, roots[0].jsonObject["id"]!!.jsonPrimitive.int)
        // The raw SAF tree URI is an internal detail — never exposed.
        assertTrue(roots.none { it.jsonObject.containsKey("uri") })
    }

    @Test
    fun `listing shows directories first then files`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.get("/api/v1/files?root=1", authHeader(token))
        assertEquals(HttpStatusCode.OK, response.status)
        val text = response.bodyAsText()
        assertEquals(listOf("sub", "a.pdf", "b.txt"), entryNames(text))
        assertEquals(listOf("dir", "file", "file"), entryTypes(text))
        val body = json.parseToJsonElement(text).jsonObject
        assertEquals("", body["path"]!!.jsonPrimitive.content)
        assertEquals(
            "Downloads",
            body["root"]!!.jsonObject["displayName"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `listing a subfolder works`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.get("/api/v1/files?root=1&path=sub", authHeader(token))
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(listOf("inner.txt"), entryNames(response.bodyAsText()))
    }

    @Test
    fun `listing requires a root parameter`() = runTestApp { fixture ->
        val token = fixture.createToken()
        assertEquals(
            HttpStatusCode.BadRequest,
            client.get("/api/v1/files", authHeader(token)).status,
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            client.get("/api/v1/files?root=abc", authHeader(token)).status,
        )
    }

    @Test
    fun `unknown root returns 404 root_not_found`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.get("/api/v1/files?root=99", authHeader(token))
        assertEquals(HttpStatusCode.NotFound, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("root_not_found", body["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun `unknown path returns 404`() = runTestApp { fixture ->
        val token = fixture.createToken()
        assertEquals(
            HttpStatusCode.NotFound,
            client.get("/api/v1/files?root=1&path=nope", authHeader(token)).status,
        )
    }

    @Test
    fun `listing a file returns 400`() = runTestApp { fixture ->
        val token = fixture.createToken()
        assertEquals(
            HttpStatusCode.BadRequest,
            client.get("/api/v1/files?root=1&path=b.txt", authHeader(token)).status,
        )
    }

    // --- Path traversal ---

    @Test
    fun `path traversal attempts are rejected with 400`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val badPaths = listOf(
            "..",
            "../",
            "sub/../..",
            "sub/../../etc",
            "/etc/passwd",
            "sub//inner.txt",
            "sub/./inner.txt",
            "a\\b",
        )
        for (bad in badPaths) {
            val encoded = java.net.URLEncoder.encode(bad, "UTF-8")
            val response = client.get(
                "/api/v1/files?root=1&path=$encoded",
                authHeader(token),
            )
            assertEquals(
                "path $bad should be rejected",
                HttpStatusCode.BadRequest,
                response.status,
            )
        }
    }

    @Test
    fun `traversal is rejected on download too`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val encoded = java.net.URLEncoder.encode("../b.txt", "UTF-8")
        assertEquals(
            HttpStatusCode.BadRequest,
            client.get(
                "/api/v1/files/download?root=1&path=$encoded",
                authHeader(token),
            ).status,
        )
    }

    // --- Auth gating ---

    @Test
    fun `file endpoints return 401 without a token`() = runTestApp {
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/files/roots").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/files?root=1").status)
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.get("/api/v1/files/download?root=1&path=b.txt").status,
        )
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.post("/api/v1/files/upload?root=1").status,
        )
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.post("/api/v1/files/mkdir").status,
        )
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.post("/api/v1/files/rename").status,
        )
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.delete("/api/v1/files?root=1&path=b.txt&confirm=true").status,
        )
    }

    // --- Download ---

    @Test
    fun `download returns file bytes with content type`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.get(
            "/api/v1/files/download?root=1&path=b.txt",
            authHeader(token),
        )
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(ContentType.Text.Plain, response.contentType())
        assertArrayEquals("hello world".toByteArray(), response.body<ByteArray>())
        assertTrue(
            response.headers[HttpHeaders.ContentDisposition]!!.startsWith("attachment"),
        )
    }

    @Test
    fun `download inline flag sets inline disposition for previews`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.get(
            "/api/v1/files/download?root=1&path=a.pdf&inline=1",
            authHeader(token),
        )
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(ContentType.Application.Pdf, response.contentType())
        assertTrue(
            response.headers[HttpHeaders.ContentDisposition]!!.startsWith("inline"),
        )
    }

    @Test
    fun `download honours range requests`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.get("/api/v1/files/download?root=1&path=b.txt") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Range, "bytes=0-4")
        }
        assertEquals(HttpStatusCode.PartialContent, response.status)
        assertEquals("bytes 0-4/11", response.headers[HttpHeaders.ContentRange])
        assertArrayEquals("hello".toByteArray(), response.body<ByteArray>())
    }

    @Test
    fun `download of unknown file returns 404`() = runTestApp { fixture ->
        val token = fixture.createToken()
        assertEquals(
            HttpStatusCode.NotFound,
            client.get(
                "/api/v1/files/download?root=1&path=missing.txt",
                authHeader(token),
            ).status,
        )
    }

    // --- Upload ---

    @Test
    fun `multipart upload stores the file`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.submitFormWithBinaryData(
            url = "/api/v1/files/upload?root=2&path=",
            formData {
                append(
                    "file",
                    "uploaded bytes".toByteArray(),
                    Headers.build {
                        append(HttpHeaders.ContentType, "text/plain")
                        append(
                            HttpHeaders.ContentDisposition,
                            "filename=\"hello.txt\"",
                        )
                    },
                )
            },
        ) {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        val uploaded = body["uploaded"]!!.jsonArray
        assertEquals(1, uploaded.size)
        assertEquals(
            "hello.txt",
            uploaded[0].jsonObject["name"]!!.jsonPrimitive.content,
        )
        assertEquals(14, uploaded[0].jsonObject["size"]!!.jsonPrimitive.int)

        // The file is really there now.
        val download = client.get(
            "/api/v1/files/download?root=2&path=hello.txt",
            authHeader(token),
        )
        assertArrayEquals("uploaded bytes".toByteArray(), download.body<ByteArray>())
    }

    @Test
    fun `upload without files returns 400`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.submitFormWithBinaryData(
            url = "/api/v1/files/upload?root=2&path=",
            formData { },
        ) {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `upload of an existing name conflicts without overwrite`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val form = formData {
            append(
                "file",
                "new content".toByteArray(),
                Headers.build {
                    append(HttpHeaders.ContentType, "text/plain")
                    append(HttpHeaders.ContentDisposition, "filename=\"b.txt\"")
                },
            )
        }
        val conflict = client.submitFormWithBinaryData(
            url = "/api/v1/files/upload?root=1&path=",
            formData = form,
        ) {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.Conflict, conflict.status)
        val body = json.parseToJsonElement(conflict.bodyAsText()).jsonObject
        assertEquals("exists", body["error"]!!.jsonPrimitive.content)
        // The original is untouched.
        val download = client.get(
            "/api/v1/files/download?root=1&path=b.txt",
            authHeader(token),
        )
        assertArrayEquals("hello world".toByteArray(), download.body<ByteArray>())

        // With overwrite=true the same upload replaces it.
        val replaced = client.submitFormWithBinaryData(
            url = "/api/v1/files/upload?root=1&path=&overwrite=true",
            formData = form,
        ) {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, replaced.status)
        val download2 = client.get(
            "/api/v1/files/download?root=1&path=b.txt",
            authHeader(token),
        )
        assertArrayEquals("new content".toByteArray(), download2.body<ByteArray>())
    }

    // --- Mkdir / rename / delete ---

    @Test
    fun `mkdir creates a folder`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.post("/api/v1/files/mkdir") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"root":2,"path":"","name":"newdir"}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val list = client.get("/api/v1/files?root=2", authHeader(token))
        assertEquals(listOf("newdir"), entryNames(list.bodyAsText()))

        val again = client.post("/api/v1/files/mkdir") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"root":2,"path":"","name":"newdir"}""")
        }
        assertEquals(HttpStatusCode.Conflict, again.status)
    }

    @Test
    fun `mkdir rejects an invalid name`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.post("/api/v1/files/mkdir") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"root":2,"path":"","name":"../evil"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `rename requires confirmation`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val unconfirmed = client.post("/api/v1/files/rename") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"root":1,"path":"b.txt","newName":"c.txt","confirm":false}""")
        }
        assertEquals(HttpStatusCode.BadRequest, unconfirmed.status)
        val body = json.parseToJsonElement(unconfirmed.bodyAsText()).jsonObject
        assertEquals("confirmation_required", body["error"]!!.jsonPrimitive.content)

        val confirmed = client.post("/api/v1/files/rename") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"root":1,"path":"b.txt","newName":"c.txt","confirm":true}""")
        }
        assertEquals(HttpStatusCode.OK, confirmed.status)
        val list = client.get("/api/v1/files?root=1", authHeader(token))
        assertTrue(entryNames(list.bodyAsText()).contains("c.txt"))
    }

    @Test
    fun `delete requires confirmation`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val unconfirmed = client.delete(
            "/api/v1/files?root=1&path=b.txt",
            authHeader(token),
        )
        assertEquals(HttpStatusCode.BadRequest, unconfirmed.status)
        val body = json.parseToJsonElement(unconfirmed.bodyAsText()).jsonObject
        assertEquals("confirmation_required", body["error"]!!.jsonPrimitive.content)

        val confirmed = client.delete(
            "/api/v1/files?root=1&path=b.txt&confirm=true",
            authHeader(token),
        )
        assertEquals(HttpStatusCode.OK, confirmed.status)
        val list = client.get("/api/v1/files?root=1", authHeader(token))
        assertTrue(!entryNames(list.bodyAsText()).contains("b.txt"))
    }

    @Test
    fun `delete removes a folder with its contents`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.delete(
            "/api/v1/files?root=1&path=sub&confirm=true",
            authHeader(token),
        )
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(
            HttpStatusCode.NotFound,
            client.get("/api/v1/files?root=1&path=sub", authHeader(token)).status,
        )
    }

    // --- View tokens ---

    @Test
    fun `view token unlocks one file download without a bearer token`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val created = client.post("/api/v1/files/view-token") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"root":1,"path":"a.pdf"}""")
        }
        assertEquals(HttpStatusCode.OK, created.status)
        val body = json.parseToJsonElement(created.bodyAsText()).jsonObject
        val viewToken = body["token"]!!.jsonPrimitive.content
        assertEquals("file:1:a.pdf", body["resource"]!!.jsonPrimitive.content)

        val download = client.get("/api/v1/files/download?root=1&path=a.pdf&t=$viewToken")
        assertEquals(HttpStatusCode.OK, download.status)
        assertArrayEquals("%PDF-fake-content".toByteArray(), download.body<ByteArray>())

        // The token does not unlock a different file.
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.get("/api/v1/files/download?root=1&path=b.txt&t=$viewToken").status,
        )
    }

    @Test
    fun `view token for unknown file returns 404`() = runTestApp { fixture ->
        val token = fixture.createToken()
        val response = client.post("/api/v1/files/view-token") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"root":1,"path":"missing.txt"}""")
        }
        assertEquals(HttpStatusCode.NotFound, response.status)
    }
}
