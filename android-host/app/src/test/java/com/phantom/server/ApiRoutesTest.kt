package com.phantom.server

import com.phantom.auth.AuthService
import com.phantom.auth.InMemoryAuthStore
import com.phantom.auth.PairRequestResult
import com.phantom.auth.PairingStatusResult
import com.phantom.auth.TestSecretProtector
import com.phantom.files.FakeFileRepository
import com.phantom.media.FakeMediaRepository
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the API routes. The real Ktor module runs in-process
 * via testApplication with a fake [DeviceInfoProvider] and a real
 * [AuthService] (in-memory store, fake clock), so the routing, JSON
 * serialization, auth interceptor and status codes are exercised without
 * a device. (What this cannot test: the Android implementations behind
 * AndroidDeviceInfoProvider and the Room store — those are verified on
 * the phone after install, per the README's verification checklist.)
 */
class ApiRoutesTest {

    private val json = Json { ignoreUnknownKeys = true }

    private val FAKE_INDEX = "<html><body>PHANTOM dashboard</body></html>".toByteArray()

    private class FakeDeviceInfoProvider : DeviceInfoProvider {
        override fun getDeviceInfo() = DeviceInfoResponse(
            model = "Test Phone",
            manufacturer = "TestCorp",
            device = "test_device",
            androidVersion = "16",
            sdkInt = 36,
            battery = BatteryInfo(percent = 73, charging = true, chargingSource = "ac"),
            internalStorage = StorageInfo(
                totalBytes = 128_000_000_000,
                availableBytes = 54_000_000_000,
                label = "Internal storage",
            ),
            externalStorage = null,
        )

        override fun deviceUptimeMillis() = 3_600_000L
    }

    private class FakeClock(var now: Long = 1_700_000_000_000L) {
        fun advance(millis: Long) {
            now += millis
        }
    }

    private class Fixture {
        val clock = FakeClock()
        val store = InMemoryAuthStore()
        val auth = AuthService(store, TestSecretProtector()) { clock.now }

        /** Runs the pairing flow directly and returns a working token. */
        suspend fun createToken(clientLabel: String = "Test Browser"): String {
            val code = auth.createPairingCode()
            val pending = auth.requestPairing(code.code, clientLabel, "127.0.0.1")
                as PairRequestResult.Pending
            auth.approvePairing(pending.pairingId)
            val status = auth.pairingStatus(pending.pairingId)
                as PairingStatusResult.Status
            return status.token!!
        }
    }

    private fun testApp(
        webAssets: WebAssetLoader? = null,
        block: suspend io.ktor.server.testing.ApplicationTestBuilder.(Fixture) -> Unit,
    ) {
        testApplication {
            val fixture = Fixture()
            application {
                phantomModule(
                    provider = FakeDeviceInfoProvider(),
                    appVersion = "0.2.0-test",
                    serverStartedAt = 1_700_000_000_000L,
                    webAssets = webAssets,
                    authService = fixture.auth,
                    media = FakeMediaRepository(),
                    files = FakeFileRepository(),
                )
            }
            block(fixture)
        }
    }

    private fun authHeader(token: String): io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
        header(HttpHeaders.Authorization, "Bearer $token")
    }

    // --- Auth gating ---

    @Test
    fun `status returns 401 without a token`() = testApp {
        val response = client.get("/api/v1/status")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("unauthorized", body["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun `device info returns 401 without a token`() = testApp {
        val response = client.get("/api/v1/device/info")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `invalid token returns 401`() = testApp {
        val response = client.get("/api/v1/status") {
            header(HttpHeaders.Authorization, "Bearer ph_notarealtoken")
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `expired session returns 401`() = testApp { fixture ->
        val token = fixture.createToken()
        val ok = client.get("/api/v1/status", authHeader(token))
        assertEquals(HttpStatusCode.OK, ok.status)
        fixture.clock.advance(AuthService.SESSION_TTL_MILLIS + 1_000)
        val expired = client.get("/api/v1/status", authHeader(token))
        assertEquals(HttpStatusCode.Unauthorized, expired.status)
    }

    // --- Protected endpoints with a valid token ---

    @Test
    fun `status returns ok with version and uptimes`() = testApp { fixture ->
        val token = fixture.createToken()
        val response = client.get("/api/v1/status", authHeader(token))
        assertEquals(HttpStatusCode.OK, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("ok", body["status"]!!.jsonPrimitive.content)
        assertEquals("PHANTOM", body["app"]!!.jsonPrimitive.content)
        assertEquals("0.2.0-test", body["version"]!!.jsonPrimitive.content)
        assertEquals(1_700_000_000_000L, body["serverStartedAt"]!!.jsonPrimitive.content.toLong())
        assertTrue(body["serverUptimeMillis"]!!.jsonPrimitive.content.toLong() >= 0)
        assertEquals(3_600_000L, body["deviceUptimeMillis"]!!.jsonPrimitive.content.toLong())
    }

    @Test
    fun `device info returns provider values`() = testApp { fixture ->
        val token = fixture.createToken()
        val response = client.get("/api/v1/device/info", authHeader(token))
        assertEquals(HttpStatusCode.OK, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("Test Phone", body["model"]!!.jsonPrimitive.content)
        assertEquals("TestCorp", body["manufacturer"]!!.jsonPrimitive.content)
        assertEquals("16", body["androidVersion"]!!.jsonPrimitive.content)
        assertEquals(36, body["sdkInt"]!!.jsonPrimitive.content.toInt())
        val battery = body["battery"]!!.jsonObject
        assertEquals(73, battery["percent"]!!.jsonPrimitive.content.toInt())
        assertEquals(true, battery["charging"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("ac", battery["chargingSource"]!!.jsonPrimitive.content)
        val storage = body["internalStorage"]!!.jsonObject
        assertEquals(128_000_000_000L, storage["totalBytes"]!!.jsonPrimitive.content.toLong())
        assertEquals(54_000_000_000L, storage["availableBytes"]!!.jsonPrimitive.content.toLong())
    }

    @Test
    fun `unknown api path returns json 404 with a token`() = testApp { fixture ->
        val token = fixture.createToken()
        val response = client.get("/api/v1/nope", authHeader(token))
        assertEquals(HttpStatusCode.NotFound, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("not_found", body["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun `unknown api path returns 401 without a token`() = testApp {
        // Auth runs before routing: route existence is not leaked.
        val response = client.get("/api/v1/nope")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `unknown api path returns json 404 even with the dashboard bundle present`() =
        testApp(webAssets = { path -> if (path == "index.html") FAKE_INDEX else null }) { fixture ->
            // Regression test for the catch-all route: with webAssets
            // present (the production shape), the SPA wildcard
            // (/{path...}) also matches /api/v1/nope. The catch-all
            // inside route("/api/v1") must win, so unknown API paths
            // get a JSON 404 — not index.html.
            val token = fixture.createToken()
            val response = client.get("/api/v1/nope", authHeader(token))
            assertEquals(HttpStatusCode.NotFound, response.status)
            assertTrue(response.contentType()?.match(ContentType.Application.Json) == true)
            val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("not_found", body["error"]!!.jsonPrimitive.content)
            // And the dashboard itself still serves.
            val home = client.get("/")
            assertEquals(HttpStatusCode.OK, home.status)
            assertEquals(FAKE_INDEX.decodeToString(), home.bodyAsText())
        }

    // --- Pairing over HTTP ---

    @Test
    fun `pairing flow over http issues a working token`() = testApp { fixture ->
        val code = fixture.auth.createPairingCode()

        // A wrong code is rejected (401) and counts as a failure.
        val wrong = client.post("/api/v1/auth/pair/request") {
            contentType(ContentType.Application.Json)
            setBody("""{"code":"000000","clientLabel":"Test Browser"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, wrong.status)

        // The right code creates a pending pairing.
        val request = client.post("/api/v1/auth/pair/request") {
            contentType(ContentType.Application.Json)
            setBody("""{"code":"${code.code}","clientLabel":"Test Browser"}""")
        }
        assertEquals(HttpStatusCode.OK, request.status)
        val requestBody = json.parseToJsonElement(request.bodyAsText()).jsonObject
        assertEquals(
            "pending_approval",
            requestBody["status"]!!.jsonPrimitive.content,
        )
        val pairingId = requestBody["pairingId"]!!.jsonPrimitive.content

        // Still pending before the phone approves; no token yet.
        val pending = client.get("/api/v1/auth/pair/status?pairingId=$pairingId")
        val pendingBody = json.parseToJsonElement(pending.bodyAsText()).jsonObject
        assertEquals("pending_approval", pendingBody["status"]!!.jsonPrimitive.content)
        assertEquals("null", pendingBody["token"].toString())

        // The phone owner approves; the next poll delivers the token.
        assertTrue(fixture.auth.approvePairing(pairingId))
        val approved = client.get("/api/v1/auth/pair/status?pairingId=$pairingId")
        val approvedBody = json.parseToJsonElement(approved.bodyAsText()).jsonObject
        assertEquals("approved", approvedBody["status"]!!.jsonPrimitive.content)
        val token = approvedBody["token"]!!.jsonPrimitive.content
        assertTrue(token.startsWith(AuthService.TOKEN_PREFIX))

        // The issued token works on a protected endpoint.
        val status = client.get("/api/v1/status", authHeader(token))
        assertEquals(HttpStatusCode.OK, status.status)
    }

    @Test
    fun `pairing status for unknown id returns 404`() = testApp {
        val response = client.get("/api/v1/auth/pair/status?pairingId=does-not-exist")
        assertEquals(HttpStatusCode.NotFound, response.status)
    }

    @Test
    fun `pair request is rate limited after five failures`() = testApp {
        repeat(5) {
            val response = client.post("/api/v1/auth/pair/request") {
                contentType(ContentType.Application.Json)
                setBody("""{"code":"000000","clientLabel":"Test"}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }
        val locked = client.post("/api/v1/auth/pair/request") {
            contentType(ContentType.Application.Json)
            setBody("""{"code":"000000","clientLabel":"Test"}""")
        }
        assertEquals(HttpStatusCode.TooManyRequests, locked.status)
        val body = json.parseToJsonElement(locked.bodyAsText()).jsonObject
        assertEquals("rate_limited", body["error"]!!.jsonPrimitive.content)
    }

    // --- Session management over HTTP ---

    @Test
    fun `logout revokes the token`() = testApp { fixture ->
        val token = fixture.createToken()
        assertEquals(
            HttpStatusCode.OK,
            client.get("/api/v1/status", authHeader(token)).status,
        )
        val logout = client.post("/api/v1/auth/logout", authHeader(token))
        assertEquals(HttpStatusCode.OK, logout.status)
        val after = client.get("/api/v1/status", authHeader(token))
        assertEquals(HttpStatusCode.Unauthorized, after.status)
    }

    @Test
    fun `sessions endpoint lists active sessions with current marker`() = testApp { fixture ->
        val first = fixture.createToken("Browser A")
        fixture.createToken("Browser B")
        val response = client.get("/api/v1/auth/sessions", authHeader(first))
        assertEquals(HttpStatusCode.OK, response.status)
        val sessions = json.parseToJsonElement(response.bodyAsText())
            .jsonObject["sessions"]!!.jsonArray
        assertEquals(2, sessions.size)
        val labels = sessions.map { it.jsonObject["clientLabel"]!!.jsonPrimitive.content }
        assertTrue(labels.contains("Browser A"))
        assertTrue(labels.contains("Browser B"))
        val current = sessions.filter {
            it.jsonObject["isCurrent"]!!.jsonPrimitive.boolean
        }
        assertEquals(1, current.size)
        assertEquals(
            "Browser A",
            current[0].jsonObject["clientLabel"]!!.jsonPrimitive.content,
        )
        // The token itself is never exposed in the listing.
        assertTrue(sessions.none { it.jsonObject.containsKey("token") })
        assertTrue(sessions.none { it.jsonObject.containsKey("tokenHash") })
    }

    @Test
    fun `revoke-all invalidates every token`() = testApp { fixture ->
        val first = fixture.createToken("Browser A")
        val second = fixture.createToken("Browser B")
        val revoke = client.post("/api/v1/auth/revoke-all", authHeader(first))
        assertEquals(HttpStatusCode.OK, revoke.status)
        val body = json.parseToJsonElement(revoke.bodyAsText()).jsonObject
        assertEquals(2, body["revokedCount"]!!.jsonPrimitive.int)
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.get("/api/v1/status", authHeader(first)).status,
        )
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.get("/api/v1/status", authHeader(second)).status,
        )
    }
}
