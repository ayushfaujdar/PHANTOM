package com.phantom.server

import com.phantom.auth.AuthService
import com.phantom.auth.BackupCodes
import com.phantom.auth.PasswordChangeResult
import com.phantom.auth.Totp
import com.phantom.auth.TotpConfirmResult
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the Phase 5 login routes (POST /auth/login,
 * GET /auth/login/status) and the security headers: the real Ktor
 * module runs in-process via testApplication with a real
 * [AuthService] (in-memory store, fake clock).
 */
class LoginRoutesTest {

    private val json = Json { ignoreUnknownKeys = true }

    private companion object {
        private const val PASSWORD = "correct horse battery staple"
    }

    /** Sets the password through the service (the phone-app path). */
    private suspend fun ServerTestFixture.setPassword() {
        val result = auth.setPassword(PASSWORD)
        assertTrue(result is PasswordChangeResult.Ok)
    }

    /** Enables 2FA through the service; returns the backup codes. */
    private suspend fun ServerTestFixture.enableTotp(): List<String> {
        val enrollment = auth.beginTotpEnrollment()
        assertNotNull(enrollment)
        val secret = Totp.base32Decode(enrollment!!.manualCode)!!
        val code = Totp.code(secret, clock.now)
        val result = auth.confirmTotpEnrollment(code)
        assertTrue(result is TotpConfirmResult.Enabled)
        return (result as TotpConfirmResult.Enabled).backupCodes
    }

    private fun loginBody(password: String, totp: String? = null): String {
        // The route test drives the HTTP layer; the body is built here
        // so each test only states its credentials.
        return buildString {
            append("{\"password\":\"")
            append(password)
            append("\"")
            if (totp != null) {
                append(",\"totp\":\"")
                append(totp)
                append("\"")
            }
            append("}")
        }
    }

    @Test
    fun `login status reports unset before setup`() = runTestApp {
        val response = client.get("/api/v1/auth/login/status")
        assertEquals(HttpStatusCode.OK, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertFalse(body["passwordSet"]!!.jsonPrimitive.boolean)
        assertFalse(body["totpEnabled"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `login before password set returns 403 password not set`() = runTestApp {
        val response = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody(loginBody(password = PASSWORD))
        }
        assertEquals(HttpStatusCode.Forbidden, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("password_not_set", body["error"]!!.jsonPrimitive.content)
        assertTrue(body["message"]!!.jsonPrimitive.content.contains("PHANTOM app"))
    }

    @Test
    fun `login with correct password returns a token that works`() = runTestApp { fixture ->
        fixture.setPassword()
        val response = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("{\"password\":\"$PASSWORD\"}")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        val token = body["token"]!!.jsonPrimitive.content
        assertTrue(token.startsWith(AuthService.TOKEN_PREFIX))
        assertTrue(body["expiresAt"]!!.jsonPrimitive.long > fixture.clock.now)
        assertTrue(body["backupCodesRemaining"] is JsonNull)
        assertFalse(body["usedBackupCode"]!!.jsonPrimitive.boolean)
        // The token opens the API.
        val status = client.get("/api/v1/status", authHeader(token))
        assertEquals(HttpStatusCode.OK, status.status)
    }

    @Test
    fun `wrong password and wrong code return the identical 401`() = runTestApp { fixture ->
        fixture.setPassword()
        fixture.enableTotp()
        val wrongPassword = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("{\"password\":\"wrong password here!\",\"totp\":\"123456\"}")
        }
        val wrongCode = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("{\"password\":\"$PASSWORD\",\"totp\":\"000000\"}")
        }
        assertEquals(HttpStatusCode.Unauthorized, wrongPassword.status)
        assertEquals(HttpStatusCode.Unauthorized, wrongCode.status)
        // The bodies must be byte-identical: the server never says
        // which half of the login was wrong.
        assertEquals(wrongPassword.bodyAsText(), wrongCode.bodyAsText())
        val body = json.parseToJsonElement(wrongCode.bodyAsText()).jsonObject
        assertEquals("invalid_login", body["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun `login with password and totp succeeds`() = runTestApp { fixture ->
        fixture.setPassword()
        val enrollment = fixture.auth.beginTotpEnrollment()!!
        val secret = Totp.base32Decode(enrollment.manualCode)!!
        fixture.auth.confirmTotpEnrollment(Totp.code(secret, fixture.clock.now))
        val code = Totp.code(secret, fixture.clock.now)
        val response = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("{\"password\":\"$PASSWORD\",\"totp\":\"$code\"}")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals(
            BackupCodes.COUNT,
            body["backupCodesRemaining"]!!.jsonPrimitive.int,
        )
        assertFalse(body["usedBackupCode"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `login with a backup code reports used backup code`() = runTestApp { fixture ->
        fixture.setPassword()
        val codes = fixture.enableTotp()
        val response = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("{\"password\":\"$PASSWORD\",\"totp\":\"${codes.first()}\"}")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertTrue(body["usedBackupCode"]!!.jsonPrimitive.boolean)
        assertEquals(
            BackupCodes.COUNT - 1,
            body["backupCodesRemaining"]!!.jsonPrimitive.int,
        )
    }

    @Test
    fun `five failed logins lock out with 429 and retry after`() = runTestApp { fixture ->
        fixture.setPassword()
        repeat(5) {
            val response = client.post("/api/v1/auth/login") {
                contentType(ContentType.Application.Json)
                setBody("{\"password\":\"wrong password here!\"}")
            }
            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }
        val locked = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("{\"password\":\"$PASSWORD\"}")
        }
        assertEquals(HttpStatusCode.TooManyRequests, locked.status)
        val body = json.parseToJsonElement(locked.bodyAsText()).jsonObject
        assertEquals("rate_limited", body["error"]!!.jsonPrimitive.content)
        val retryAfter = locked.headers[HttpHeaders.RetryAfter]
        assertNotNull(retryAfter)
        assertTrue(retryAfter!!.toInt() > 0)
    }

    @Test
    fun `login status after setup reports password and totp`() = runTestApp { fixture ->
        fixture.setPassword()
        val before = client.get("/api/v1/auth/login/status")
        val beforeBody = json.parseToJsonElement(before.bodyAsText()).jsonObject
        assertTrue(beforeBody["passwordSet"]!!.jsonPrimitive.boolean)
        assertFalse(beforeBody["totpEnabled"]!!.jsonPrimitive.boolean)
        fixture.enableTotp()
        val after = client.get("/api/v1/auth/login/status")
        val afterBody = json.parseToJsonElement(after.bodyAsText()).jsonObject
        assertTrue(afterBody["passwordSet"]!!.jsonPrimitive.boolean)
        assertTrue(afterBody["totpEnabled"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `security headers are present on 200s and on 401s`() = runTestApp {
        val ok = client.get("/api/v1/auth/login/status")
        assertEquals(HttpStatusCode.OK, ok.status)
        assertSecurityHeaders(ok.headers)
        val unauthorized = client.get("/api/v1/status")
        assertEquals(HttpStatusCode.Unauthorized, unauthorized.status)
        assertSecurityHeaders(unauthorized.headers)
    }

    @Test
    fun `sessions list includes origin ip and created via`() = runTestApp { fixture ->
        fixture.setPassword()
        val login = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("{\"password\":\"$PASSWORD\"}")
        }
        val token = json.parseToJsonElement(login.bodyAsText())
            .jsonObject["token"]!!.jsonPrimitive.content
        val response = client.get("/api/v1/auth/sessions", authHeader(token))
        assertEquals(HttpStatusCode.OK, response.status)
        val sessions = json.parseToJsonElement(response.bodyAsText())
            .jsonObject["sessions"]!!.jsonArray
        assertEquals(1, sessions.size)
        val session = sessions[0].jsonObject
        assertEquals("login", session["createdVia"]!!.jsonPrimitive.content)
        val ipElement = session["createdFromIp"]!!
        assertTrue(ipElement !is JsonNull)
        val ip = ipElement.jsonPrimitive.content
        assertTrue(ip.isNotBlank())
    }

    @Test
    fun `malformed login body returns 400`() = runTestApp {
        val response = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("{\"notPassword\":true}")
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("bad_request", body["error"]!!.jsonPrimitive.content)
    }

    private fun assertSecurityHeaders(headers: io.ktor.http.Headers) {
        // Ktor 2.3.12's HttpHeaders has no constants for these four
        // headers (they arrived in Ktor 3.x) — string literals.
        assertEquals("nosniff", headers["X-Content-Type-Options"])
        assertEquals("DENY", headers["X-Frame-Options"])
        assertEquals("no-referrer", headers["Referrer-Policy"])
        val csp = headers["Content-Security-Policy"]
        assertNotNull(csp)
        assertTrue(csp!!.contains("default-src 'self'"))
        assertTrue(csp.contains("frame-ancestors 'none'"))
    }
}
