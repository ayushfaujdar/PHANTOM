package com.phantom.server

import android.content.Context
import com.phantom.BuildConfig
import com.phantom.auth.AuthService
import com.phantom.auth.ClientSession
import com.phantom.auth.LoginResult
import com.phantom.auth.PairRequestResult
import com.phantom.auth.PairingStatusResult
import com.phantom.files.FilePaths
import com.phantom.files.FileRepository
import com.phantom.files.FileResult
import com.phantom.media.MediaQuery
import com.phantom.media.MediaRepository
import com.phantom.media.MediaSort
import com.phantom.media.MediaType
import com.phantom.media.MediaDeleteOutcome
import com.phantom.search.SearchOutcome
import com.phantom.search.SearchQuery
import com.phantom.search.SearchService
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.http.content.streamProvider
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import java.io.InputStream
import java.io.OutputStream
import kotlinx.serialization.json.Json

/**
 * Loads one file from the website bundle. In production this reads the
 * compiled React output from `assets/web/`; in JVM unit tests it is null
 * (no assets on the JVM) and the web routes answer 404.
 */
typealias WebAssetLoader = (relativePath: String) -> ByteArray?

/** Call attribute holding the validated session for authenticated routes. */
val AUTH_SESSION_KEY = AttributeKey<ClientSession>("phantom.auth.session")

/** API paths that do not require a session token (the auth bootstrap). */
private val PUBLIC_API_PATHS = setOf(
    "/api/v1/auth/pair/request",
    "/api/v1/auth/pair/status",
    // Phase 5: password + TOTP login for the public route, and the
    // login-status probe the login page uses to show the right fields.
    "/api/v1/auth/login",
    "/api/v1/auth/login/status",
)

/**
 * Security headers for every response (Phase 5). The CSP is scoped to
 * the SPA: the dashboard loads no external resources (system fonts
 * only), so `default-src 'self'` holds. `style-src 'unsafe-inline'` is
 * needed because one component (the progress bar in Card.tsx) sets a
 * width through an inline style. `img-src`/`media-src` allow `blob:`
 * (thumbnails fetched into blob URLs) and `data:` (QR-code images
 * rendered from data URIs in the phone app's web views).
 *
 * Note: Ktor 2.3.12's HttpHeaders has no constants for these four
 * headers (they arrived in Ktor 3.x), so the names are string
 * literals here.
 */
private const val HEADER_X_CONTENT_TYPE_OPTIONS = "X-Content-Type-Options"
private const val HEADER_X_FRAME_OPTIONS = "X-Frame-Options"
private const val HEADER_REFERRER_POLICY = "Referrer-Policy"
private const val HEADER_CONTENT_SECURITY_POLICY = "Content-Security-Policy"
private const val CONTENT_SECURITY_POLICY =
    "default-src 'self'; " +
        "script-src 'self'; " +
        "style-src 'self' 'unsafe-inline'; " +
        "img-src 'self' blob: data:; " +
        "media-src 'self' blob:; " +
        "connect-src 'self'; " +
        "font-src 'self'; " +
        "frame-ancestors 'none'; " +
        "base-uri 'self'; " +
        "form-action 'self'"

/**
 * Ktor module wiring for PHANTOM. Kept as a top-level function (rather
 * than a method on [PhantomServer]) so JVM unit tests can install the
 * exact same routes with fakes via testApplication.
 *
 * @param provider source of live device facts.
 * @param appVersion application version string (BuildConfig in prod).
 * @param serverStartedAt epoch millis the server started (0 in tests).
 * @param webAssets loader for the bundled React site, or null to disable
 *   the web routes (JVM tests).
 * @param authService pairing codes, tokens and sessions (Phase 2).
 * @param media MediaStore access (Phase 3 Gallery).
 * @param files SAF folder access (Phase 3 File Manager).
 * @param search semantic photo search (Phase 4); defaults to a
 *   not-configured service that reports model_not_ready.
 * @param viewTokens short-lived single-resource tokens for elements that
 *   cannot send an Authorization header (Phase 3).
 * @param audit appends one audit-log entry (event, detail); a no-op in
 *   tests, Room-backed in production.
 */
fun Application.phantomModule(
    provider: DeviceInfoProvider,
    appVersion: String,
    serverStartedAt: Long,
    webAssets: WebAssetLoader?,
    authService: AuthService,
    media: MediaRepository,
    files: FileRepository,
    search: SearchService = SearchService.NOT_CONFIGURED,
    viewTokens: ViewTokenService = ViewTokenService(),
    audit: suspend (String, String?) -> Unit = { _, _ -> },
) {
    install(ContentNegotiation) {
        // encodeDefaults = true: every field declared in the shared
        // contract (shared/api-contracts/) is always present on the
        // wire, including false/null defaults such as
        // MediaDeleteResponse.needsConfirmation. The dashboard reads
        // those fields as required, so omitting them would break the
        // contract (and the media-delete test caught exactly that).
        json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
    }
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            call.respond(
                HttpStatusCode.InternalServerError,
                ErrorResponse(
                    error = "internal_error",
                    message = cause.message ?: "Unexpected server error",
                ),
            )
        }
        // NOTE: no status(HttpStatusCode.NotFound) handler here, on
        // purpose. Ktor's StatusPages fires a status handler for EVERY
        // 404 response, including ones a route already answered with a
        // specific body (e.g. the file lister's "root_not_found") - and
        // replaces that body with the generic one. Unknown /api/*
        // paths are answered by the explicit catch-all route at the end
        // of route("/api/v1") instead, which only fires when no real
        // route matched.
    }

    // Security headers on EVERY response (Phase 5), including the early
    // 401s from the auth intercept below. Registered first, so it runs
    // first within the Plugins phase — headers are appended to the
    // response object here and survive whichever handler answers.
    // (Ktor's DefaultHeaders plugin only sets Server/Date, so this is
    // a hand-written intercept.)
    intercept(ApplicationCallPipeline.Plugins) {
        call.response.headers.append(
            HEADER_X_CONTENT_TYPE_OPTIONS, "nosniff",
        )
        call.response.headers.append(HEADER_X_FRAME_OPTIONS, "DENY")
        call.response.headers.append(HEADER_REFERRER_POLICY, "no-referrer")
        call.response.headers.append(
            HEADER_CONTENT_SECURITY_POLICY, CONTENT_SECURITY_POLICY,
        )
    }

    // Bearer auth for every /api/* path except the auth bootstrap.
    // Runs in the Plugins phase, before routing: an unauthenticated
    // request gets 401 even for an unknown path (route existence is not
    // leaked), while an authenticated request to an unknown path gets the
    // JSON 404 from StatusPages. The dashboard's static assets are not
    // /api/* paths, so they stay public — the React app itself shows the
    // login screen when it has no valid session.
    //
    // View-token fallback (Phase 3): a thumbnail, media stream or file
    // download may carry a short-lived single-resource token (?t=...)
    // instead of a Bearer token, because <img>, <video>, <iframe> and
    // anchor downloads cannot send an Authorization header. The token
    // unlocks exactly one resource and nothing else.
    intercept(ApplicationCallPipeline.Plugins) {
        val path = call.request.path()
        if (!path.startsWith("/api/") || path in PUBLIC_API_PATHS) return@intercept
        val token = call.request.headers[HttpHeaders.Authorization]
            ?.removePrefix("Bearer")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val session = token?.let { authService.validateToken(it) }
        if (session != null) {
            call.attributes.put(AUTH_SESSION_KEY, session)
            return@intercept
        }
        val viewToken = call.request.queryParameters["t"]
        val resource = viewResourceFor(path, call.request.queryParameters)
        if (viewToken != null && resource != null &&
            viewTokens.validate(viewToken, resource)
        ) {
            return@intercept
        }
        call.respond(
            HttpStatusCode.Unauthorized,
            ErrorResponse(
                error = "unauthorized",
                message = "A valid session token is required. " +
                    "Log in, or pair this browser from the PHANTOM app " +
                    "on your phone.",
            ),
        )
        finish()
        return@intercept
    }

    routing {
        route("/api/v1") {
            // --- Public: pairing bootstrap (no token yet) ---

            post("/auth/pair/request") {
                val request = try {
                    call.receive<PairRequest>()
                } catch (_: Exception) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "Expected JSON { code, clientLabel? }",
                        ),
                    )
                    return@post
                }
                val label = (request.clientLabel?.trim().orEmpty())
                    .ifEmpty { "Browser" }.take(100)
                when (val result = authService.requestPairing(
                    code = request.code.trim(),
                    clientLabel = label,
                    remoteHost = call.request.local.remoteHost,
                )) {
                    is PairRequestResult.Pending -> call.respond(
                        PairResponse(
                            pairingId = result.pairingId,
                            status = "pending_approval",
                            expiresAt = result.expiresAt,
                        ),
                    )
                    is PairRequestResult.Rejected -> call.respond(
                        HttpStatusCode.Unauthorized,
                        ErrorResponse(
                            error = "pairing_rejected",
                            message = when (result.reason) {
                                "expired_code" -> "That pairing code has expired. " +
                                    "Generate a new one on your phone."
                                else -> "That pairing code is not valid. " +
                                    "Check the 6 digits shown on your phone."
                            },
                        ),
                    )
                    is PairRequestResult.RateLimited -> call.respond(
                        HttpStatusCode.TooManyRequests,
                        ErrorResponse(
                            error = "rate_limited",
                            message = "Too many failed attempts. Try again in " +
                                "${result.retryAfterSeconds} seconds.",
                        ),
                    )
                }
            }

            get("/auth/pair/status") {
                val pairingId = call.request.queryParameters["pairingId"]
                if (pairingId.isNullOrBlank()) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "Query parameter pairingId is required.",
                        ),
                    )
                    return@get
                }
                when (val result = authService.pairingStatus(pairingId)) {
                    is PairingStatusResult.Status -> call.respond(
                        PairStatusResponse(
                            pairingId = pairingId,
                            status = result.state.wireName,
                            token = result.token,
                            expiresAt = result.expiresAt,
                        ),
                    )
                    PairingStatusResult.Unknown -> call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "not_found",
                            message = "Unknown pairing request. It may have expired.",
                        ),
                    )
                }
            }

            // --- Public: password + TOTP login (Phase 5, remote) ---

            post("/auth/login") {
                val request = try {
                    call.receive<LoginRequest>()
                } catch (_: Exception) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "Expected JSON { password, totp?, clientLabel? }",
                        ),
                    )
                    return@post
                }
                val label = (request.clientLabel?.trim().orEmpty())
                    .ifEmpty { "Browser" }.take(100)
                when (
                    val result = authService.login(
                        password = request.password,
                        totpCode = request.totp?.trim()?.takeIf { it.isNotEmpty() },
                        clientLabel = label,
                        remoteHost = call.request.local.remoteHost,
                    )
                ) {
                    is LoginResult.Success -> call.respond(
                        LoginResponse(
                            token = result.token,
                            expiresAt = result.expiresAt,
                            backupCodesRemaining = result.backupCodesRemaining,
                            usedBackupCode = result.usedBackupCode,
                        ),
                    )
                    LoginResult.InvalidLogin -> call.respond(
                        HttpStatusCode.Unauthorized,
                        ErrorResponse(
                            error = "invalid_login",
                            // Deliberately generic: the server never says
                            // whether the password or the code was wrong.
                            message = "Invalid password or code. " +
                                "Check both and try again.",
                        ),
                    )
                    LoginResult.PasswordNotSet -> call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorResponse(
                            error = "password_not_set",
                            message = "Remote login is not set up yet. " +
                                "Set a password in the PHANTOM app on your phone.",
                        ),
                    )
                    is LoginResult.RateLimited -> {
                        call.response.headers.append(
                            HttpHeaders.RetryAfter,
                            result.retryAfterSeconds.toString(),
                        )
                        call.respond(
                            HttpStatusCode.TooManyRequests,
                            ErrorResponse(
                                error = "rate_limited",
                                message = "Too many failed login attempts. " +
                                    "Try again in ${result.retryAfterSeconds} seconds.",
                            ),
                        )
                    }
                }
            }

            get("/auth/login/status") {
                val state = authService.getLoginSecurityState()
                call.respond(
                    LoginStatusResponse(
                        passwordSet = state.passwordSet,
                        totpEnabled = state.totpEnabled,
                    ),
                )
            }

            // --- Authenticated: everything below requires a Bearer token
            // (or, for single-resource reads, a valid view token) ---

            get("/status") {
                val now = System.currentTimeMillis()
                call.respond(
                    StatusResponse(
                        status = "ok",
                        app = "PHANTOM",
                        version = appVersion,
                        serverStartedAt = serverStartedAt,
                        serverUptimeMillis = if (serverStartedAt > 0) {
                            now - serverStartedAt
                        } else {
                            0
                        },
                        deviceUptimeMillis = provider.deviceUptimeMillis(),
                    ),
                )
            }
            get("/device/info") {
                call.respond(provider.getDeviceInfo())
            }

            post("/auth/logout") {
                val session = call.attributes[AUTH_SESSION_KEY]
                authService.revokeSession(session.id)
                call.respond(OkResponse())
            }

            get("/auth/sessions") {
                val current = call.attributes[AUTH_SESSION_KEY]
                val sessions = authService.listActiveSessions().map {
                    SessionInfo(
                        id = it.id,
                        clientLabel = it.clientLabel,
                        createdAt = it.createdAt,
                        expiresAt = it.expiresAt,
                        lastSeenAt = it.lastSeenAt,
                        isCurrent = it.id == current.id,
                        createdFromIp = it.createdFromIp,
                        createdVia = it.createdVia,
                    )
                }
                call.respond(SessionsResponse(sessions))
            }

            post("/auth/revoke-all") {
                val count = authService.revokeAllSessions()
                call.respond(RevokeAllResponse(revokedCount = count))
            }

            // --- Gallery (Phase 3): MediaStore photos and videos ---

            get("/media") {
                val access = media.accessState()
                val type = when (
                    call.request.queryParameters["type"]?.lowercase() ?: "all"
                ) {
                    "image" -> MediaType.IMAGE
                    "video" -> MediaType.VIDEO
                    "all" -> MediaType.ALL
                    else -> {
                        call.respond(
                            HttpStatusCode.BadRequest,
                            ErrorResponse(
                                error = "bad_request",
                                message = "type must be image, video or all.",
                            ),
                        )
                        return@get
                    }
                }
                val forbidden = when (type) {
                    MediaType.IMAGE -> !access.imagesAllowed
                    MediaType.VIDEO -> !access.videosAllowed
                    MediaType.ALL -> !access.granted
                }
                if (forbidden) {
                    call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorResponse(
                            error = "permission_required",
                            message = "Photo access is not granted. Grant it " +
                                "in the PHANTOM app on your phone.",
                        ),
                    )
                    return@get
                }
                val sort = when (
                    call.request.queryParameters["sort"]?.lowercase() ?: "newest"
                ) {
                    "newest" -> MediaSort.NEWEST
                    "oldest" -> MediaSort.OLDEST
                    "largest" -> MediaSort.LARGEST
                    else -> {
                        call.respond(
                            HttpStatusCode.BadRequest,
                            ErrorResponse(
                                error = "bad_request",
                                message = "sort must be newest, oldest or largest.",
                            ),
                        )
                        return@get
                    }
                }
                val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 50)
                    .coerceIn(1, 100)
                val offset = (call.request.queryParameters["offset"]?.toLongOrNull() ?: 0L)
                    .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                val result = media.listMedia(
                    MediaQuery(
                        type = type,
                        bucket = call.request.queryParameters["bucket"]
                            ?.takeIf { it.isNotBlank() },
                        fromMs = call.request.queryParameters["from"]?.toLongOrNull(),
                        toMs = call.request.queryParameters["to"]?.toLongOrNull(),
                        search = call.request.queryParameters["q"]
                            ?.takeIf { it.isNotBlank() },
                        sort = sort,
                        limit = limit,
                        offset = offset,
                    ),
                )
                call.respond(
                    MediaListResponse(
                        items = result.items,
                        total = result.total,
                        hasMore = result.hasMore,
                        limitedAccess = result.limitedAccess,
                    ),
                )
            }

            get("/media/buckets") {
                if (!media.accessState().granted) {
                    call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorResponse(
                            error = "permission_required",
                            message = "Photo access is not granted. Grant it " +
                                "in the PHANTOM app on your phone.",
                        ),
                    )
                    return@get
                }
                call.respond(
                    MediaBucketsResponse(
                        buckets = media.listBuckets().map {
                            MediaBucketInfo(name = it.name, count = it.count)
                        },
                    ),
                )
            }

            // --- Smart Search (Phase 4): on-device semantic photo search ---
            // Declared before /media/{id}: Ktor prefers constant segments
            // over parameters, so /media/search always wins over
            // /media/{id}="search" — and a test proves both route correctly.

            get("/media/search") {
                val q = call.request.queryParameters["q"]?.trim()
                if (q.isNullOrBlank()) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "q (a description of the photo) is required.",
                        ),
                    )
                    return@get
                }
                val type = when (
                    call.request.queryParameters["type"]?.lowercase() ?: "all"
                ) {
                    "image" -> MediaType.IMAGE
                    "video" -> MediaType.VIDEO
                    "all" -> null
                    else -> {
                        call.respond(
                            HttpStatusCode.BadRequest,
                            ErrorResponse(
                                error = "bad_request",
                                message = "type must be image, video or all.",
                            ),
                        )
                        return@get
                    }
                }
                val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 20)
                    .coerceIn(1, 50)
                when (
                    val outcome = search.search(
                        SearchQuery(
                            text = q,
                            fromMs = call.request.queryParameters["from"]?.toLongOrNull(),
                            toMs = call.request.queryParameters["to"]?.toLongOrNull(),
                            type = type,
                            limit = limit,
                        ),
                    )
                ) {
                    is SearchOutcome.Results -> call.respond(
                        MediaSearchResponse(
                            results = outcome.results.map {
                                SearchResultItem(item = it.item, score = it.score)
                            },
                            indexedCount = outcome.indexedCount,
                            totalCount = outcome.totalCount,
                        ),
                    )
                    SearchOutcome.ModelNotReady -> call.respond(
                        HttpStatusCode.Conflict,
                        ErrorResponse(
                            error = "model_not_ready",
                            message = "The search model is not downloaded yet. " +
                                "Download it from the PHANTOM app on your phone.",
                        ),
                    )
                    is SearchOutcome.IndexEmpty -> call.respond(
                        MediaSearchResponse(
                            results = emptyList(),
                            indexedCount = 0,
                            totalCount = outcome.totalCount,
                            indexEmpty = true,
                        ),
                    )
                    SearchOutcome.PermissionRequired -> call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorResponse(
                            error = "permission_required",
                            message = "Photo access is not granted. Grant it " +
                                "in the PHANTOM app on your phone.",
                        ),
                    )
                    is SearchOutcome.Failed -> call.respond(
                        HttpStatusCode.InternalServerError,
                        ErrorResponse(
                            error = "search_failed",
                            message = outcome.message,
                        ),
                    )
                }
            }

            get("/search/status") {
                val status = search.status()
                call.respond(
                    SearchStatusResponse(
                        modelState = status.modelState,
                        modelDownloadProgress = status.modelDownloadProgress,
                        indexedCount = status.indexedCount,
                        totalCount = status.totalCount,
                        indexingState = status.indexingState,
                        indexingSkipped = status.indexingSkipped,
                        modelVersion = status.modelVersion,
                        error = status.error,
                    ),
                )
            }

            get("/media/{id}") {
                val id = call.parameters["id"]?.toLongOrNull()
                if (id == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "Media id must be a number.",
                        ),
                    )
                    return@get
                }
                if (!media.accessState().granted) {
                    call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorResponse(
                            error = "permission_required",
                            message = "Photo access is not granted. Grant it " +
                                "in the PHANTOM app on your phone.",
                        ),
                    )
                    return@get
                }
                val item = media.getMedia(id)
                if (item == null) {
                    call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "not_found",
                            message = "No photo or video with id $id.",
                        ),
                    )
                } else {
                    call.respond(item)
                }
            }

            get("/media/{id}/thumb") {
                val id = call.parameters["id"]?.toLongOrNull()
                if (id == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "Media id must be a number.",
                        ),
                    )
                    return@get
                }
                if (!media.accessState().granted) {
                    call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorResponse(
                            error = "permission_required",
                            message = "Photo access is not granted. Grant it " +
                                "in the PHANTOM app on your phone.",
                        ),
                    )
                    return@get
                }
                val bytes = media.thumbnailBytes(id)
                if (bytes == null) {
                    call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "not_found",
                            message = "No thumbnail for media id $id.",
                        ),
                    )
                } else {
                    call.respondBytes(bytes, ContentType.Image.JPEG)
                }
            }

            get("/media/{id}/stream") {
                val id = call.parameters["id"]?.toLongOrNull()
                if (id == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "Media id must be a number.",
                        ),
                    )
                    return@get
                }
                if (!media.accessState().granted) {
                    call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorResponse(
                            error = "permission_required",
                            message = "Photo access is not granted. Grant it " +
                                "in the PHANTOM app on your phone.",
                        ),
                    )
                    return@get
                }
                val opened = media.openStream(id)
                if (opened == null) {
                    call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "not_found",
                            message = "No photo or video with id $id.",
                        ),
                    )
                    return@get
                }
                val download = call.request.queryParameters["download"] == "1"
                call.respondStream(
                    stream = opened.stream,
                    mimeType = opened.mimeType,
                    size = opened.size,
                    fileName = opened.name,
                    inline = !download,
                )
            }

            post("/media/{id}/view-token") {
                val id = call.parameters["id"]?.toLongOrNull()
                if (id == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "Media id must be a number.",
                        ),
                    )
                    return@post
                }
                if (!media.accessState().granted) {
                    call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorResponse(
                            error = "permission_required",
                            message = "Photo access is not granted. Grant it " +
                                "in the PHANTOM app on your phone.",
                        ),
                    )
                    return@post
                }
                if (media.getMedia(id) == null) {
                    call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "not_found",
                            message = "No photo or video with id $id.",
                        ),
                    )
                    return@post
                }
                val resource = ViewTokenService.mediaResource(id)
                val (token, expiresAt) = viewTokens.create(resource)
                call.respond(ViewTokenResponse(token, expiresAt, resource))
            }

            delete("/media/{id}") {
                val id = call.parameters["id"]?.toLongOrNull()
                if (id == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "Media id must be a number.",
                        ),
                    )
                    return@delete
                }
                if (!media.accessState().granted) {
                    call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorResponse(
                            error = "permission_required",
                            message = "Photo access is not granted. Grant it " +
                                "in the PHANTOM app on your phone.",
                        ),
                    )
                    return@delete
                }
                when (val outcome = media.deleteMedia(id)) {
                    MediaDeleteOutcome.Deleted -> {
                        audit("media_deleted", "id=$id")
                        call.respond(MediaDeleteResponse(deleted = true))
                    }
                    is MediaDeleteOutcome.NeedsConfirmation -> call.respond(
                        MediaDeleteResponse(
                            deleted = false,
                            needsConfirmation = true,
                            message = outcome.message,
                        ),
                    )
                    MediaDeleteOutcome.NotFound -> call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "not_found",
                            message = "No photo or video with id $id.",
                        ),
                    )
                    is MediaDeleteOutcome.Failed -> call.respond(
                        MediaDeleteResponse(
                            deleted = false,
                            message = outcome.message,
                        ),
                    )
                }
            }

            // --- File Manager (Phase 3): SAF granted folders ---

            get("/files/roots") {
                call.respond(FileRootsResponse(roots = files.listRoots()))
            }

            get("/files") {
                val rootId = call.request.queryParameters["root"]?.toLongOrNull()
                if (rootId == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "Query parameter root (a granted-folder id) is required.",
                        ),
                    )
                    return@get
                }
                val path = call.request.queryParameters["path"] ?: ""
                if (FilePaths.segments(path) == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "That path is not valid inside a granted folder.",
                        ),
                    )
                    return@get
                }
                when (val result = files.listDirectory(rootId, path)) {
                    is FileResult.Ok -> {
                        val root = files.listRoots().firstOrNull { it.id == rootId }
                        if (root == null) {
                            call.respond(
                                HttpStatusCode.NotFound,
                                ErrorResponse(
                                    error = "root_not_found",
                                    message = "No granted folder with id $rootId.",
                                ),
                            )
                        } else {
                            call.respond(
                                FileListResponse(root = root, path = path, items = result.value),
                            )
                        }
                    }
                    is FileResult.RootNotFound -> call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "root_not_found",
                            message = "No granted folder with id $rootId.",
                        ),
                    )
                    is FileResult.NotFound -> call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "not_found",
                            message = "No folder at that path.",
                        ),
                    )
                    is FileResult.NotDirectory -> call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "That path is a file, not a folder.",
                        ),
                    )
                    is FileResult.AccessRevoked -> call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorResponse(
                            error = "access_revoked",
                            message = "That folder is no longer accessible — " +
                                "re-grant it in the PHANTOM app on your phone.",
                        ),
                    )
                    is FileResult.AlreadyExists -> call.respond(
                        HttpStatusCode.Conflict,
                        ErrorResponse(
                            error = "exists",
                            message = "An item with that name already exists.",
                        ),
                    )
                    is FileResult.Failed -> call.respond(
                        HttpStatusCode.InternalServerError,
                        ErrorResponse(error = "internal_error", message = result.message),
                    )
                }
            }

            get("/files/download") {
                val rootId = call.request.queryParameters["root"]?.toLongOrNull()
                if (rootId == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "Query parameter root (a granted-folder id) is required.",
                        ),
                    )
                    return@get
                }
                val path = call.request.queryParameters["path"]
                if (path.isNullOrBlank() || FilePaths.segments(path) == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "Query parameter path is required and must be valid.",
                        ),
                    )
                    return@get
                }
                when (val result = files.openFile(rootId, path)) {
                    is FileResult.Ok -> {
                        val inline = call.request.queryParameters["inline"] == "1"
                        call.respondStream(
                            stream = result.value.stream,
                            mimeType = result.value.mimeType,
                            size = result.value.size,
                            fileName = result.value.name,
                            inline = inline,
                        )
                    }
                    is FileResult.RootNotFound -> call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "root_not_found",
                            message = "No granted folder with id $rootId.",
                        ),
                    )
                    is FileResult.NotFound -> call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "not_found",
                            message = "No file at that path.",
                        ),
                    )
                    is FileResult.AccessRevoked -> call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorResponse(
                            error = "access_revoked",
                            message = "That folder is no longer accessible — " +
                                "re-grant it in the PHANTOM app on your phone.",
                        ),
                    )
                    is FileResult.NotDirectory,
                    is FileResult.AlreadyExists -> call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "That path cannot be downloaded.",
                        ),
                    )
                    is FileResult.Failed -> call.respond(
                        HttpStatusCode.InternalServerError,
                        ErrorResponse(error = "internal_error", message = result.message),
                    )
                }
            }

            post("/files/upload") {
                val rootId = call.request.queryParameters["root"]?.toLongOrNull()
                if (rootId == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "Query parameter root (a granted-folder id) is required.",
                        ),
                    )
                    return@post
                }
                val path = call.request.queryParameters["path"] ?: ""
                if (FilePaths.segments(path) == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "That path is not valid inside a granted folder.",
                        ),
                    )
                    return@post
                }
                val multipart = try {
                    call.receiveMultipart()
                } catch (_: Exception) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "Expected a multipart upload.",
                        ),
                    )
                    return@post
                }
                // Overwrite comes from the query string (not a form
                // field) so multipart part order cannot change the
                // outcome: ?overwrite=true replaces existing files.
                val overwrite = call.request.queryParameters["overwrite"] == "true"
                var hadFile = false
                var failure: Pair<HttpStatusCode, ErrorResponse>? = null
                val uploaded = mutableListOf<UploadedFileInfo>()
                multipart.forEachPart { part ->
                    try {
                        when (part) {
                            is PartData.FileItem -> {
                                hadFile = true
                                if (failure == null) {
                                    val fileName = part.originalFileName
                                        ?.substringAfterLast('/')
                                        ?.substringAfterLast('\\')
                                        ?: "file"
                                    if (!FilePaths.isValidName(fileName)) {
                                        failure = HttpStatusCode.BadRequest to
                                            ErrorResponse(
                                                error = "bad_request",
                                                message = "\"$fileName\" is not a valid file name.",
                                            )
                                    } else {
                                        val mime = part.contentType?.toString()
                                            ?: "application/octet-stream"
                                        // `use` cannot wrap a suspend call, so
                                        // the stream is closed explicitly.
                                        val input = part.streamProvider()
                                        val result = try {
                                            files.createFile(
                                                rootId = rootId,
                                                relativePath = path,
                                                name = fileName,
                                                mimeType = mime,
                                                overwrite = overwrite,
                                                content = input,
                                            )
                                        } finally {
                                            try {
                                                input.close()
                                            } catch (_: Exception) {
                                                // Already closed; nothing to do.
                                            }
                                        }
                                        when (result) {
                                            is FileResult.Ok -> uploaded +=
                                                UploadedFileInfo(fileName, result.value)
                                            is FileResult.AlreadyExists -> failure =
                                                HttpStatusCode.Conflict to ErrorResponse(
                                                    error = "exists",
                                                    message = "\"$fileName\" already exists " +
                                                        "in this folder.",
                                                )
                                            is FileResult.RootNotFound -> failure =
                                                HttpStatusCode.NotFound to ErrorResponse(
                                                    error = "root_not_found",
                                                    message = "No granted folder with id $rootId.",
                                                )
                                            is FileResult.NotFound -> failure =
                                                HttpStatusCode.NotFound to ErrorResponse(
                                                    error = "not_found",
                                                    message = "No folder at that path.",
                                                )
                                            is FileResult.NotDirectory -> failure =
                                                HttpStatusCode.BadRequest to ErrorResponse(
                                                    error = "bad_request",
                                                    message = "That path is a file, not a folder.",
                                                )
                                            is FileResult.AccessRevoked -> failure =
                                                HttpStatusCode.Forbidden to ErrorResponse(
                                                    error = "access_revoked",
                                                    message = "That folder is no longer " +
                                                        "accessible — re-grant it in the " +
                                                        "PHANTOM app on your phone.",
                                                )
                                            is FileResult.Failed -> failure =
                                                HttpStatusCode.InternalServerError to
                                                ErrorResponse(
                                                    error = "internal_error",
                                                    message = result.message,
                                                )
                                        }
                                    }
                                }
                            }
                            else -> Unit
                        }
                    } finally {
                        part.dispose()
                    }
                }
                val error = failure
                when {
                    error != null -> call.respond(error.first, error.second)
                    !hadFile -> call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "No files were uploaded.",
                        ),
                    )
                    else -> {
                        audit(
                            "file_uploaded",
                            "root=$rootId path=$path count=${uploaded.size}",
                        )
                        call.respond(FileUploadResponse(uploaded = uploaded))
                    }
                }
            }

            post("/files/mkdir") {
                val request = try {
                    call.receive<MkdirRequest>()
                } catch (_: Exception) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "Expected JSON { root, path, name }.",
                        ),
                    )
                    return@post
                }
                if (!FilePaths.isValidName(request.name)) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "\"${request.name}\" is not a valid folder name.",
                        ),
                    )
                    return@post
                }
                if (FilePaths.segments(request.path) == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "That path is not valid inside a granted folder.",
                        ),
                    )
                    return@post
                }
                when (val result = files.createDirectory(request.root, request.path, request.name)) {
                    is FileResult.Ok -> {
                        audit(
                            "file_mkdir",
                            "root=${request.root} path=${request.path} name=${request.name}",
                        )
                        call.respond(OkResponse())
                    }
                    is FileResult.AlreadyExists -> call.respond(
                        HttpStatusCode.Conflict,
                        ErrorResponse(
                            error = "exists",
                            message = "\"${request.name}\" already exists in this folder.",
                        ),
                    )
                    is FileResult.RootNotFound -> call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "root_not_found",
                            message = "No granted folder with id ${request.root}.",
                        ),
                    )
                    is FileResult.NotFound -> call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "not_found",
                            message = "No folder at that path.",
                        ),
                    )
                    is FileResult.NotDirectory -> call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "That path is a file, not a folder.",
                        ),
                    )
                    is FileResult.AccessRevoked -> call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorResponse(
                            error = "access_revoked",
                            message = "That folder is no longer accessible — " +
                                "re-grant it in the PHANTOM app on your phone.",
                        ),
                    )
                    is FileResult.Failed -> call.respond(
                        HttpStatusCode.InternalServerError,
                        ErrorResponse(error = "internal_error", message = result.message),
                    )
                }
            }

            post("/files/rename") {
                val request = try {
                    call.receive<RenameRequest>()
                } catch (_: Exception) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "Expected JSON { root, path, newName, confirm }.",
                        ),
                    )
                    return@post
                }
                if (!request.confirm) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "confirmation_required",
                            message = "Renaming requires confirm=true — " +
                                "the dashboard asks you to confirm first.",
                        ),
                    )
                    return@post
                }
                if (!FilePaths.isValidName(request.newName)) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "\"${request.newName}\" is not a valid name.",
                        ),
                    )
                    return@post
                }
                if (FilePaths.segments(request.path) == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "That path is not valid inside a granted folder.",
                        ),
                    )
                    return@post
                }
                when (val result = files.rename(request.root, request.path, request.newName)) {
                    is FileResult.Ok -> {
                        audit(
                            "file_renamed",
                            "root=${request.root} path=${request.path} " +
                                "newName=${request.newName}",
                        )
                        call.respond(OkResponse())
                    }
                    is FileResult.AlreadyExists -> call.respond(
                        HttpStatusCode.Conflict,
                        ErrorResponse(
                            error = "exists",
                            message = "\"${request.newName}\" already exists in this folder.",
                        ),
                    )
                    is FileResult.RootNotFound -> call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "root_not_found",
                            message = "No granted folder with id ${request.root}.",
                        ),
                    )
                    is FileResult.NotFound -> call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "not_found",
                            message = "No file or folder at that path.",
                        ),
                    )
                    is FileResult.AccessRevoked -> call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorResponse(
                            error = "access_revoked",
                            message = "That folder is no longer accessible — " +
                                "re-grant it in the PHANTOM app on your phone.",
                        ),
                    )
                    is FileResult.NotDirectory,
                    is FileResult.Failed -> call.respond(
                        HttpStatusCode.InternalServerError,
                        ErrorResponse(
                            error = "internal_error",
                            message = (result as? FileResult.Failed)?.message
                                ?: "Rename failed.",
                        ),
                    )
                }
            }

            delete("/files") {
                val rootId = call.request.queryParameters["root"]?.toLongOrNull()
                if (rootId == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "Query parameter root (a granted-folder id) is required.",
                        ),
                    )
                    return@delete
                }
                if (call.request.queryParameters["confirm"] != "true") {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "confirmation_required",
                            message = "Deleting requires confirm=true — " +
                                "the dashboard asks you to confirm first.",
                        ),
                    )
                    return@delete
                }
                val path = call.request.queryParameters["path"]
                if (path.isNullOrBlank() || FilePaths.segments(path) == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "Query parameter path is required and must be valid.",
                        ),
                    )
                    return@delete
                }
                when (val result = files.delete(rootId, path)) {
                    is FileResult.Ok -> {
                        audit("file_deleted", "root=$rootId path=$path")
                        call.respond(OkResponse())
                    }
                    is FileResult.RootNotFound -> call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "root_not_found",
                            message = "No granted folder with id $rootId.",
                        ),
                    )
                    is FileResult.NotFound -> call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "not_found",
                            message = "No file or folder at that path.",
                        ),
                    )
                    is FileResult.AccessRevoked -> call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorResponse(
                            error = "access_revoked",
                            message = "That folder is no longer accessible — " +
                                "re-grant it in the PHANTOM app on your phone.",
                        ),
                    )
                    is FileResult.NotDirectory,
                    is FileResult.AlreadyExists -> call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "That path cannot be deleted.",
                        ),
                    )
                    is FileResult.Failed -> call.respond(
                        HttpStatusCode.InternalServerError,
                        ErrorResponse(error = "internal_error", message = result.message),
                    )
                }
            }

            post("/files/view-token") {
                val request = try {
                    call.receive<FileViewTokenRequest>()
                } catch (_: Exception) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "Expected JSON { root, path }.",
                        ),
                    )
                    return@post
                }
                if (FilePaths.segments(request.path) == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "That path is not valid inside a granted folder.",
                        ),
                    )
                    return@post
                }
                // The token is only minted for a file that exists — open
                // and close it without reading (cheap existence check).
                when (val opened = files.openFile(request.root, request.path)) {
                    is FileResult.Ok -> {
                        try {
                            opened.value.stream.close()
                        } catch (_: Exception) {
                            // Already closed; nothing to do.
                        }
                        val resource = ViewTokenService.fileResource(request.root, request.path)
                        val (token, expiresAt) = viewTokens.create(resource)
                        call.respond(ViewTokenResponse(token, expiresAt, resource))
                    }
                    is FileResult.RootNotFound -> call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "root_not_found",
                            message = "No granted folder with id ${request.root}.",
                        ),
                    )
                    is FileResult.NotFound -> call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "not_found",
                            message = "No file at that path.",
                        ),
                    )
                    is FileResult.AccessRevoked -> call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorResponse(
                            error = "access_revoked",
                            message = "That folder is no longer accessible — " +
                                "re-grant it in the PHANTOM app on your phone.",
                        ),
                    )
                    is FileResult.NotDirectory,
                    is FileResult.AlreadyExists -> call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            error = "bad_request",
                            message = "That path cannot be previewed or downloaded.",
                        ),
                    )
                    is FileResult.Failed -> call.respond(
                        HttpStatusCode.InternalServerError,
                        ErrorResponse(error = "internal_error", message = opened.message),
                    )
                }
            }

            // Catch-all for unknown /api/v1/* paths, any method. Defined
            // last: Ktor prefers constant and parameter segments over
            // this tailcard, so real routes always win. (This replaces
            // the Phase 2 StatusPages status(404) handler — see the note
            // there — and also fixes a production gap: without it, an
            // unknown /api/* GET fell through to the SPA wildcard below
            // and got index.html instead of a JSON 404.)
            route("{...}") {
                handle {
                    call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "not_found",
                            message = "No such API endpoint: ${call.request.path()}",
                        ),
                    )
                }
            }
        }

        if (webAssets != null) {
            // Serve the bundled React dashboard. Exact asset matches win;
            // anything else (a client-side route) falls back to index.html
            // so the SPA router can take over.
            get("/{path...}") {
                val requested = call.parameters.getAll("path")
                    ?.joinToString("/")?.trim('/') ?: ""
                val bytes = when {
                    requested.isEmpty() -> webAssets("index.html")
                    else -> webAssets(requested) ?: webAssets("index.html")
                }
                if (bytes == null) {
                    call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "not_found",
                            message = "Website bundle is missing index.html",
                        ),
                    )
                    return@get
                }
                val contentType = contentTypeFor(requested.ifEmpty { "index.html" })
                call.respondBytes(bytes, contentType)
            }
            get("/") {
                val bytes = webAssets("index.html")
                if (bytes == null) {
                    call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(
                            error = "not_found",
                            message = "Website bundle is missing index.html",
                        ),
                    )
                } else {
                    call.respondBytes(bytes, ContentType.Text.Html)
                }
            }
        }
    }
}

/**
 * The resource key a view token must unlock for this request, or null
 * when the path is not a view-tokenable resource (thumbnails, media
 * streams, file downloads). The auth interceptor uses this to decide
 * whether a `?t=` token may stand in for a Bearer token.
 */
private fun viewResourceFor(path: String, params: Parameters): String? {
    val mediaMatch = Regex("^/api/v1/media/(\\d+)/(thumb|stream)$").matchEntire(path)
    if (mediaMatch != null) {
        return ViewTokenService.mediaResource(mediaMatch.groupValues[1].toLong())
    }
    if (path == "/api/v1/files/download") {
        val root = params["root"]?.toLongOrNull() ?: return null
        val filePath = params["path"] ?: return null
        return ViewTokenService.fileResource(root, filePath)
    }
    return null
}

/** One byte range from a `Range: bytes=start-end` header (inclusive). */
private data class ByteRange(val start: Long, val end: Long)

/**
 * Parses a single-range `Range` header against a known file [size].
 * Returns null when there is no usable range (full file is served).
 * Returns ByteRange(-1, -1) when the range is unsatisfiable (416).
 */
private fun parseRangeHeader(header: String?, size: Long): ByteRange? {
    if (header == null || size <= 0) return null
    val value = header.trim()
    if (!value.startsWith("bytes=")) return null
    val spec = value.removePrefix("bytes=").trim()
    // Only single ranges are supported; a multi-range header is ignored
    // (the full file is served instead of a 416).
    if (spec.contains(",")) return null
    val parts = spec.split("-", limit = 2)
    if (parts.size != 2) return null
    return try {
        val startPart = parts[0].trim()
        val endPart = parts[1].trim()
        when {
            startPart.isEmpty() && endPart.isNotEmpty() -> {
                // Suffix range: the last N bytes.
                val suffix = endPart.toLong()
                if (suffix <= 0) null else ByteRange(maxOf(0, size - suffix), size - 1)
            }
            startPart.isNotEmpty() -> {
                val start = startPart.toLong()
                if (start < 0 || start >= size) return ByteRange(-1, -1)
                val end = if (endPart.isEmpty()) {
                    size - 1
                } else {
                    minOf(endPart.toLong(), size - 1)
                }
                if (end < start) null else ByteRange(start, end)
            }
            else -> null
        }
    } catch (_: NumberFormatException) {
        null
    }
}

/**
 * Streams a file to the client with HTTP range support (video players
 * and PDF viewers need it to seek). The [stream] is always closed by
 * this function, even on failure.
 */
private suspend fun ApplicationCall.respondStream(
    stream: InputStream,
    mimeType: String,
    size: Long,
    fileName: String,
    inline: Boolean,
) {
    val contentType = try {
        ContentType.parse(mimeType)
    } catch (_: Exception) {
        ContentType.Application.OctetStream
    }
    val disposition = (if (inline) "inline" else "attachment") +
        "; filename=\"${sanitizeFileName(fileName)}\""
    response.headers.append(HttpHeaders.AcceptRanges, "bytes")
    response.headers.append(HttpHeaders.ContentDisposition, disposition)
    val range = parseRangeHeader(request.headers[HttpHeaders.Range], size)
    try {
        when {
            range == null -> {
                if (size > 0) response.headers.append(HttpHeaders.ContentLength, size.toString())
                respondOutputStream(contentType, HttpStatusCode.OK) {
                    stream.copyTo(this)
                }
            }
            range.start < 0 -> {
                response.headers.append(HttpHeaders.ContentRange, "bytes */$size")
                respond(
                    HttpStatusCode.RequestedRangeNotSatisfiable,
                    ErrorResponse(
                        error = "bad_request",
                        message = "Requested range is not satisfiable.",
                    ),
                )
            }
            else -> {
                val length = range.end - range.start + 1
                response.headers.append(HttpHeaders.ContentLength, length.toString())
                response.headers.append(
                    HttpHeaders.ContentRange,
                    "bytes ${range.start}-${range.end}/$size",
                )
                respondOutputStream(contentType, HttpStatusCode.PartialContent) {
                    skipFully(stream, range.start)
                    copyBounded(stream, this, length)
                }
            }
        }
    } finally {
        try {
            stream.close()
        } catch (_: Exception) {
            // Already closed; nothing to do.
        }
    }
}

/** Skips exactly [bytes] bytes (InputStream.skip may skip less). */
private fun skipFully(input: InputStream, bytes: Long) {
    var remaining = bytes
    while (remaining > 0) {
        val skipped = input.skip(remaining)
        if (skipped <= 0) {
            // skip() may legally return 0; read a byte instead.
            if (input.read() == -1) break
            remaining -= 1
        } else {
            remaining -= skipped
        }
    }
}

/** Copies at most [bytes] bytes from [input] to [out]. */
private fun copyBounded(input: InputStream, out: OutputStream, bytes: Long) {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var remaining = bytes
    while (remaining > 0) {
        val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
        if (read == -1) break
        out.write(buffer, 0, read)
        remaining -= read
    }
    out.flush()
}

/** Makes a file name safe for a Content-Disposition header value. */
private fun sanitizeFileName(name: String): String {
    val cleaned = name.map { c ->
        if (c.code in 32..126 && c != '"' && c != '\\') c else '_'
    }.joinToString("")
    return cleaned.ifEmpty { "file" }.take(200)
}

private fun contentTypeFor(path: String): ContentType = when (
    path.substringAfterLast('.', "").lowercase()
) {
    "html" -> ContentType.Text.Html
    "css" -> ContentType.Text.CSS
    "js", "mjs" -> ContentType.Application.JavaScript
    "json" -> ContentType.Application.Json
    "png" -> ContentType.Image.PNG
    "jpg", "jpeg" -> ContentType.Image.JPEG
    "gif" -> ContentType.Image.GIF
    "svg" -> ContentType.Image.SVG
    "ico" -> ContentType.Image.XIcon
    "woff" -> ContentType.parse("font/woff")
    "woff2" -> ContentType.parse("font/woff2")
    "ttf" -> ContentType.parse("font/ttf")
    "map" -> ContentType.Application.Json
    else -> ContentType.Application.OctetStream
}

/**
 * The embedded Ktor (CIO) server. One instance per [PhantomService] run;
 * the service owns its lifecycle (start on Start, stop on Stop/destroy).
 *
 * Port 8081 is deliberate: Muse Bridge already uses 8080 on this phone,
 * and PHANTOM must be able to run alongside it.
 */
class PhantomServer(
    context: Context,
    private val authService: AuthService,
    private val media: MediaRepository,
    private val files: FileRepository,
    private val search: SearchService = SearchService.NOT_CONFIGURED,
    private val port: Int = DEFAULT_PORT,
    private val provider: DeviceInfoProvider = AndroidDeviceInfoProvider(context),
    private val appVersion: String = BuildConfig.VERSION_NAME,
    private val viewTokens: ViewTokenService = ViewTokenService(),
    private val audit: suspend (String, String?) -> Unit = { _, _ -> },
) {
    companion object {
        const val DEFAULT_PORT = 8081
    }

    private val assets = context.assets
    // In Ktor 2.x, embeddedServer() returns the engine itself (there is
    // no EmbeddedServer wrapper type — that was Ktor 1.x).
    private var engine: ApplicationEngine? = null

    /** Epoch millis the server last started, or 0 when stopped. */
    @Volatile
    var startedAtMillis: Long = 0L
        private set

    val isRunning: Boolean get() = engine != null

    /** Starts the server (blocking until bound). Throws on port conflict. */
    fun start() {
        if (engine != null) return
        startedAtMillis = System.currentTimeMillis()
        val loader: WebAssetLoader = { relativePath ->
            try {
                assets.open("web/$relativePath").use { it.readBytes() }
            } catch (_: Exception) {
                null
            }
        }
        engine = embeddedServer(CIO, port = port) {
            phantomModule(
                provider, appVersion, startedAtMillis, loader, authService,
                media, files, search, viewTokens, audit,
            )
        }.start(wait = false)
    }

    /** Stops the server, waiting briefly for in-flight requests. */
    fun stop() {
        try {
            engine?.stop(gracePeriodMillis = 500, timeoutMillis = 2_000)
        } catch (_: Exception) {
            // Already stopped; nothing to do.
        }
        engine = null
        startedAtMillis = 0L
    }
}
