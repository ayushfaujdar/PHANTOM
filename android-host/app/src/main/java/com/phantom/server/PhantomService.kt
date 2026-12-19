package com.phantom.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.phantom.MainActivity
import com.phantom.PhantomApp
import com.phantom.database.AuditLogEntity
import com.phantom.database.SessionEntity
import com.phantom.files.SafFileRepository
import com.phantom.search.IndexingState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service hosting the [PhantomServer].
 *
 * Shows a persistent "PHANTOM is running" notification with a Stop action.
 * Declared as a dataSync foreground service (see manifest). Started and
 * stopped from MainActivity via [ACTION_START] / [ACTION_STOP].
 *
 * Lifecycle notes (proven by the earlier Muse Bridge app on this phone):
 * - Android 15+ gives dataSync services a 6-hour daily runtime quota; the
 *   system may stop the service after that and the user restarts it.
 * - A port conflict (e.g. a stale instance) fails visibly: the service
 *   stops itself instead of pretending to run.
 *
 * Each server run is recorded in Room: one [SessionEntity] row (closed on
 * stop) and an audit-log entry, so the database is genuinely exercised
 * from Phase 1 rather than being dead code.
 */
class PhantomService : Service() {

    companion object {
        const val ACTION_START = "com.phantom.START"
        const val ACTION_STOP = "com.phantom.STOP"

        /** Start a Smart Search index build (Phase 4) in the service scope. */
        const val ACTION_START_INDEXING = "com.phantom.START_INDEXING"

        /** Cancel a running Smart Search index build (Phase 4). */
        const val ACTION_STOP_INDEXING = "com.phantom.STOP_INDEXING"
        const val CHANNEL_ID = "phantom_service"
        const val NOTIF_ID = 1

        /** True while the server is up. Read by MainActivity for its status. */
        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private var server: PhantomServer? = null
    private var sessionId: Long = -1L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var indexingObserver: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopServer()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_INDEXING -> {
                // Indexing runs in this service's scope so Android keeps
                // it alive; it needs the server running (the indexer
                // reports through the service notification).
                if (server != null) {
                    (application as PhantomApp).searchIndexer.start(scope)
                }
                return START_STICKY
            }
            ACTION_STOP_INDEXING -> {
                (application as PhantomApp).searchIndexer.cancel()
                return START_STICKY
            }
            else -> startServer()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopServer()
        scope.cancel()
        super.onDestroy()
    }

    private fun startServer() {
        if (server != null) return
        createChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            @Suppress("DEPRECATION")
            startForeground(NOTIF_ID, notification)
        }
        try {
            val app = application as PhantomApp
            val authService = app.authService
            val media = app.mediaRepository
            val files = SafFileRepository(applicationContext, app.database.fileRootDao())
            val audit: suspend (String, String?) -> Unit = { event, detail ->
                try {
                    app.database.auditLogDao().insert(
                        AuditLogEntity(
                            timestamp = System.currentTimeMillis(),
                            event = event,
                            detail = detail,
                        ),
                    )
                } catch (_: Exception) {
                    // Audit logging must never break the operation.
                }
            }
            val phantomServer = PhantomServer(
                context = applicationContext,
                authService = authService,
                media = media,
                files = files,
                search = app.searchService,
                audit = audit,
            )
            phantomServer.start()
            server = phantomServer
            isRunning = true
            observeIndexing(app)
            recordSessionStarted(phantomServer.startedAtMillis)
        } catch (e: Exception) {
            // Port already in use (e.g. a stale instance) — fail visibly.
            isRunning = false
            server = null
            recordAudit("server_start_failed", e.message ?: e.javaClass.simpleName)
            stopSelf()
        }
    }

    private fun stopServer() {
        val startedAt = server?.startedAtMillis ?: 0L
        indexingObserver?.cancel()
        indexingObserver = null
        try {
            server?.stop()
        } catch (_: Exception) {
            // Already stopped; nothing to do.
        }
        server = null
        isRunning = false
        if (sessionId != -1L) {
            val id = sessionId
            sessionId = -1L
            recordSessionEnded(id, startedAt)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    /**
     * While the server runs, mirror the Smart Search indexing progress
     * into the foreground notification so the user can see the build
     * proceeding without opening the app.
     */
    private fun observeIndexing(app: PhantomApp) {
        indexingObserver?.cancel()
        indexingObserver = scope.launch {
            app.searchIndexer.state.collect { state ->
                val manager = getSystemService(NotificationManager::class.java)
                    ?: return@collect
                val subtitle = when (state) {
                    is IndexingState.Indexing ->
                        "Indexing photos… ${state.indexed}/${state.total}"
                    is IndexingState.Completed ->
                        "Search index complete: ${state.indexed}/${state.total} photos"
                    is IndexingState.Failed ->
                        "Search indexing failed: ${state.message}"
                    is IndexingState.Cancelled ->
                        "Search indexing paused: ${state.indexed}/${state.total} photos"
                    is IndexingState.Idle -> null
                }
                manager.notify(NOTIF_ID, buildNotification(subtitle))
            }
        }
    }

    private fun recordSessionStarted(startedAtMillis: Long) {
        val db = (application as PhantomApp).database
        scope.launch {
            try {
                sessionId = db.sessionDao().insert(
                    SessionEntity(
                        startedAt = startedAtMillis,
                        serverPort = PhantomServer.DEFAULT_PORT,
                    ),
                )
                db.auditLogDao().insert(
                    AuditLogEntity(
                        timestamp = startedAtMillis,
                        event = "server_started",
                        detail = "port=${PhantomServer.DEFAULT_PORT}",
                    ),
                )
            } catch (_: Exception) {
                // The database must never take the server down.
            }
        }
    }

    private fun recordSessionEnded(id: Long, startedAtMillis: Long) {
        val db = (application as PhantomApp).database
        val endedAt = System.currentTimeMillis()
        scope.launch {
            try {
                db.sessionDao().endSession(id, endedAt)
                db.auditLogDao().insert(
                    AuditLogEntity(
                        timestamp = endedAt,
                        event = "server_stopped",
                        detail = "session=$id uptime_ms=${endedAt - startedAtMillis}",
                    ),
                )
            } catch (_: Exception) {
                // The database must never take the server down.
            }
        }
    }

    private fun recordAudit(event: String, detail: String?) {
        val db = (application as PhantomApp).database
        scope.launch {
            try {
                db.auditLogDao().insert(
                    AuditLogEntity(
                        timestamp = System.currentTimeMillis(),
                        event = event,
                        detail = detail,
                    ),
                )
            } catch (_: Exception) {
                // Best effort only.
            }
        }
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "PHANTOM",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps the PHANTOM server running"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(subtitle: String? = null): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = Intent(this, PhantomService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("PHANTOM is running")
            .setContentText(
                subtitle ?: "Dashboard on port ${PhantomServer.DEFAULT_PORT}",
            )
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(openPending)
            .addAction(
                Notification.Action.Builder(null, "Stop", stopPending).build(),
            )
            .setOngoing(true)
            .build()
    }
}
