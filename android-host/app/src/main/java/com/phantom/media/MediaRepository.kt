package com.phantom.media

import com.phantom.server.MediaItem
import java.io.InputStream

/**
 * Access to the phone's photos and videos (MediaStore).
 *
 * The production implementation ([AndroidMediaRepository]) reads real
 * Android APIs. Unit tests inject a fake so the Ktor routes can be
 * exercised on the JVM without a device or emulator.
 *
 * All methods are suspend: MediaStore queries and thumbnail decoding are
 * blocking I/O and must never run on a request thread unshifted.
 */
interface MediaRepository {

    /** Current photo/video permission state (see [MediaAccessState]). */
    fun accessState(): MediaAccessState

    /** Paginated, filtered media list, newest first by default. */
    suspend fun listMedia(query: MediaQuery): MediaListResult

    /** Album (bucket) names with item counts, for the Gallery filter. */
    suspend fun listBuckets(): List<MediaBucket>

    /** One item's metadata, or null when the id does not exist. */
    suspend fun getMedia(id: Long): MediaItem?

    /**
     * Thumbnail bytes (JPEG, ~512px) for one item, or null when the item
     * does not exist or no thumbnail can be produced.
     */
    suspend fun thumbnailBytes(id: Long): ByteArray?

    /**
     * Opens the full file for streaming. The caller must close the
     * returned stream. Null when the item does not exist or cannot be
     * opened.
     */
    suspend fun openStream(id: Long): MediaStream?

    /**
     * Deletes one item. On Android 11+ deleting media another app created
     * needs a system confirmation dialog the server cannot show — that
     * case returns [MediaDeleteOutcome.NeedsConfirmation] and the delete
     * is honestly reported as not done.
     */
    suspend fun deleteMedia(id: Long): MediaDeleteOutcome
}

/** Photo/video permission state, as reported to the dashboard. */
data class MediaAccessState(
    /** READ_MEDIA_IMAGES (or legacy storage) is granted. */
    val imagesAllowed: Boolean,
    /** READ_MEDIA_VIDEO (or legacy storage) is granted. */
    val videosAllowed: Boolean,
    /**
     * Android 14+ partial access: the user picked selected photos only
     * (READ_MEDIA_VISUAL_USER_SELECTED). The Gallery shows only those
     * photos and says so in the UI.
     */
    val limited: Boolean,
) {
    /** At least one media type is readable. */
    val granted: Boolean get() = imagesAllowed || videosAllowed
}

/** Which media types a list query covers. */
enum class MediaType {
    IMAGE,
    VIDEO,
    ALL,
}

/** Sort order for a list query. */
enum class MediaSort {
    NEWEST,
    OLDEST,
    LARGEST,
}

/** Filters for [MediaRepository.listMedia]. */
data class MediaQuery(
    val type: MediaType = MediaType.ALL,
    /** Album name (MediaStore BUCKET_DISPLAY_NAME), or null for all. */
    val bucket: String? = null,
    /** Earliest effective date (epoch millis), or null. */
    val fromMs: Long? = null,
    /** Latest effective date (epoch millis), or null. */
    val toMs: Long? = null,
    /** Case-insensitive substring match on the file name, or null. */
    val search: String? = null,
    val sort: MediaSort = MediaSort.NEWEST,
    /** Page size, clamped to 1..100 by the route. */
    val limit: Int = 50,
    /** Items to skip, >= 0. */
    val offset: Int = 0,
)

/** One page of [MediaRepository.listMedia]. */
data class MediaListResult(
    val items: List<MediaItem>,
    /** Total items matching the filters (before pagination). */
    val total: Int,
    /** True when more items exist beyond this page. */
    val hasMore: Boolean,
    /** True when the app only has partial (selected-photos) access. */
    val limitedAccess: Boolean,
)

/** One album (bucket) with its item count. */
data class MediaBucket(
    val name: String,
    val count: Int,
)

/** An open media file, ready to stream. The caller must close [stream]. */
data class MediaStream(
    val stream: InputStream,
    /** MIME type, e.g. "image/jpeg". */
    val mimeType: String,
    /** File size in bytes (MediaStore SIZE; may be 0 when unknown). */
    val size: Long,
    /** File name, for Content-Disposition. */
    val name: String,
)

/** Outcome of [MediaRepository.deleteMedia] — never claims success falsely. */
sealed interface MediaDeleteOutcome {
    /** The item was deleted. */
    data object Deleted : MediaDeleteOutcome

    /** No item with that id exists. */
    data object NotFound : MediaDeleteOutcome

    /**
     * Android refused the delete without a system confirmation dialog
     * (Android 11+ for media another app created). The file is still
     * there; the user must delete it from the phone itself.
     */
    data class NeedsConfirmation(val message: String) : MediaDeleteOutcome

    /** The delete failed for another reason. */
    data class Failed(val message: String) : MediaDeleteOutcome
}
