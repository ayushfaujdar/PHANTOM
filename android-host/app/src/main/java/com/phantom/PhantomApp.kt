package com.phantom

import android.app.Application
import android.util.Log
import androidx.room.Room
import com.phantom.auth.AuthService
import com.phantom.auth.KeystoreSecretProtector
import com.phantom.auth.RoomAuthStore
import com.phantom.database.PhantomDatabase
import com.phantom.media.AndroidMediaRepository
import com.phantom.media.MediaRepository
import com.phantom.search.Embedder
import com.phantom.search.ModelManager
import com.phantom.search.OnnxEmbedder
import com.phantom.search.RoomSearchService
import com.phantom.search.SearchIndexer
import com.phantom.search.SearchService
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Application entry point. Owns the Room database singleton so the
 * service and the UI share one instance (Room databases are expensive to
 * open and must not be created per call). Also owns the [AuthService]:
 * the Ktor server (via PhantomService) and the control panel
 * (MainActivity) share one instance, so pairing requests created by the
 * server are visible to the UI for approval, and vice versa.
 *
 * Phase 4 adds the Smart Search singletons: the [ModelManager] (model
 * download + verification), the [SearchIndexer] (embedding index build)
 * and the [SearchService] (query execution). The ONNX [Embedder] is
 * created lazily on first use — session creation takes ~1s and the
 * model may not be downloaded yet.
 */
class PhantomApp : Application() {

    /** Lazily opened on first use; built once for the process lifetime. */
    val database: PhantomDatabase by lazy {
        Room.databaseBuilder(this, PhantomDatabase::class.java, PhantomDatabase.NAME)
            .addMigrations(*com.phantom.database.Migrations.ALL)
            .build()
    }

    /**
     * Pairing codes, session tokens and rate limiting (Phase 2) plus
     * password + TOTP login (Phase 5). The TOTP secret is encrypted
     * with a Keystore-backed key before it reaches Room.
     */
    val authService: AuthService by lazy {
        AuthService(RoomAuthStore(database), KeystoreSecretProtector(this))
    }

    /**
     * MediaStore access, shared by the server and the search indexer
     * (the repository is stateless — one instance is enough).
     */
    val mediaRepository: MediaRepository by lazy {
        AndroidMediaRepository(this)
    }

    /** Smart Search model download + verification (Phase 4). */
    val modelManager: ModelManager by lazy {
        ModelManager(File(filesDir, "search"))
    }

    /** Smart Search index build (Phase 4). Runs in the service's scope. */
    val searchIndexer: SearchIndexer by lazy {
        SearchIndexer(
            media = mediaRepository,
            dao = database.mediaEmbeddingDao(),
            embedderProvider = { getEmbedder() },
        )
    }

    /** Smart Search query execution (Phase 4). */
    val searchService: SearchService by lazy {
        RoomSearchService(
            dao = database.mediaEmbeddingDao(),
            media = mediaRepository,
            embedderProvider = { getEmbedder() },
            modelStateProvider = { modelManager.state.value },
            indexingStateProvider = { searchIndexer.state.value },
        )
    }

    private var embedder: Embedder? = null
    private val embedderLock = Mutex()

    /**
     * The ONNX embedder, created lazily on first use. Returns null when
     * the model is not downloaded; if the model files exist but the
     * sessions fail to load (corrupt download), the failure is reported
     * on the model state so the UI can offer a re-download.
     */
    suspend fun getEmbedder(): Embedder? = embedderLock.withLock {
        embedder?.let { return it }
        if (!modelManager.isReady()) return null
        try {
            val created = OnnxEmbedder.create(modelManager.modelDir)
            embedder = created
            created
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load the search model", e)
            modelManager.reportLoadFailure(e.message ?: "Could not load the search model")
            null
        }
    }

    /** Drop the cached embedder (after the model files are deleted). */
    suspend fun dropEmbedder() = embedderLock.withLock {
        (embedder as? OnnxEmbedder)?.close()
        embedder = null
    }

    companion object {
        private const val TAG = "PhantomApp"
    }
}
