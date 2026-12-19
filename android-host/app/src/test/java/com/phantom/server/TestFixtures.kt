package com.phantom.server

import com.phantom.auth.AuthService
import com.phantom.auth.InMemoryAuthStore
import com.phantom.auth.PairRequestResult
import com.phantom.auth.PairingStatusResult
import com.phantom.auth.TestSecretProtector
import com.phantom.files.FakeFileRepository
import com.phantom.media.FakeMediaRepository
import com.phantom.search.FakeSearchService
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication

/**
 * Shared harness for the route tests (Phases 2–3): the real Ktor module
 * runs in-process via testApplication with a fake [DeviceInfoProvider],
 * a real [AuthService] (in-memory store, fake clock), a fake media
 * repository, a fake file repository, and a [ViewTokenService] on the
 * same fake clock — so auth, view-token expiry and rate limiting can be
 * driven by moving time.
 */
class ServerTestFixture(
    val media: FakeMediaRepository = FakeMediaRepository(),
    val files: FakeFileRepository = FakeFileRepository(),
    val search: FakeSearchService = FakeSearchService(),
) {
    val clock = FakeClock()
    val store = InMemoryAuthStore()
    val auth = AuthService(store, TestSecretProtector()) { clock.now }
    val viewTokens = ViewTokenService(clock = { clock.now })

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

    class FakeClock(var now: Long = 1_700_000_000_000L) {
        fun advance(millis: Long) {
            now += millis
        }
    }

    class FakeDeviceInfoProvider : DeviceInfoProvider {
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
}

/** Runs [block] against the real Ktor module with [fixture]'s fakes. */
fun runTestApp(
    fixture: ServerTestFixture = ServerTestFixture(),
    block: suspend ApplicationTestBuilder.(ServerTestFixture) -> Unit,
) {
    testApplication {
        application {
            phantomModule(
                provider = ServerTestFixture.FakeDeviceInfoProvider(),
                appVersion = "0.3.0-test",
                serverStartedAt = 1_700_000_000_000L,
                webAssets = null,
                authService = fixture.auth,
                media = fixture.media,
                files = fixture.files,
                search = fixture.search,
                viewTokens = fixture.viewTokens,
            )
        }
        block(fixture)
    }
}

/** Authorization header builder for a session token. */
fun authHeader(token: String): io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
    header(HttpHeaders.Authorization, "Bearer $token")
}
