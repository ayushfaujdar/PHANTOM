package com.phantom.media

import com.phantom.server.MediaItem

/**
 * In-memory [MediaRepository] for JVM unit tests. MediaStore needs the
 * Android framework, so the real [AndroidMediaRepository] cannot run on
 * the JVM; this implementation keeps the same filtering, sorting and
 * pagination semantics over a fixed item list.
 *
 * Stream content is deterministic: byte i of an item's stream is
 * (i % 251), so range requests can assert exact bytes.
 */
class FakeMediaRepository(
    items: List<MediaItem> = defaultItems(),
    var access: MediaAccessState = MediaAccessState(
        imagesAllowed = true,
        videosAllowed = true,
        limited = false,
    ),
    /** Ids whose delete returns NeedsConfirmation (Android 11+ behaviour). */
    var refuseDeleteIds: Set<Long> = emptySet(),
) : MediaRepository {

    companion object {
        /** Five items across two buckets, mixed types, dates and sizes. */
        fun defaultItems(): List<MediaItem> = listOf(
            MediaItem(
                id = 1, name = "IMG_beach.jpg", mimeType = "image/jpeg",
                type = "image", dateTaken = 1_700_010_000_000L,
                dateAdded = 1_700_010_000_000L, size = 100,
                width = 4000, height = 3000, bucket = "Camera",
                path = "DCIM/Camera/IMG_beach.jpg",
            ),
            MediaItem(
                id = 2, name = "VID_birthday.mp4", mimeType = "video/mp4",
                type = "video", dateTaken = 1_700_020_000_000L,
                dateAdded = 1_700_020_000_000L, size = 250,
                width = 1920, height = 1080, durationMs = 30_000,
                bucket = "Camera", path = "DCIM/Camera/VID_birthday.mp4",
            ),
            MediaItem(
                id = 3, name = "IMG_receipt.jpg", mimeType = "image/jpeg",
                type = "image", dateTaken = 1_700_005_000_000L,
                dateAdded = 1_700_005_000_000L, size = 50,
                width = 1200, height = 900, bucket = "Screenshots",
                path = "Pictures/Screenshots/IMG_receipt.jpg",
            ),
            MediaItem(
                id = 4, name = "VID_concert.mp4", mimeType = "video/mp4",
                type = "video", dateTaken = 1_700_030_000_000L,
                dateAdded = 1_700_030_000_000L, size = 400,
                width = 3840, height = 2160, durationMs = 120_000,
                bucket = "Camera", path = "DCIM/Camera/VID_concert.mp4",
            ),
            MediaItem(
                id = 5, name = "IMG_note.png", mimeType = "image/png",
                type = "image", dateTaken = null,
                dateAdded = 1_700_015_000_000L, size = 75,
                width = 800, height = 600, bucket = "Screenshots",
                path = "Pictures/Screenshots/IMG_note.png",
            ),
        )

        /** Deterministic stream bytes for an item of [size] bytes. */
        fun contentFor(size: Long): ByteArray =
            ByteArray(size.toInt()) { (it % 251).toByte() }
    }

    private val store = items.toMutableList()

    override fun accessState(): MediaAccessState = access

    override suspend fun listMedia(query: MediaQuery): MediaListResult {
        val includeImages = query.type != MediaType.VIDEO && access.imagesAllowed
        val includeVideos = query.type != MediaType.IMAGE && access.videosAllowed
        val filtered = store.asSequence()
            .filter {
                (it.type == "image" && includeImages) ||
                    (it.type == "video" && includeVideos)
            }
            .filter { query.bucket == null || it.bucket == query.bucket }
            .filter {
                val effective = it.dateTaken?.takeIf { d -> d > 0 } ?: it.dateAdded
                (query.fromMs == null || effective >= query.fromMs) &&
                    (query.toMs == null || effective <= query.toMs)
            }
            .filter {
                query.search.isNullOrBlank() ||
                    it.name.contains(query.search, ignoreCase = true)
            }
            .toList()
        val sorted = when (query.sort) {
            MediaSort.NEWEST -> filtered.sortedByDescending {
                it.dateTaken?.takeIf { d -> d > 0 } ?: it.dateAdded
            }
            MediaSort.OLDEST -> filtered.sortedBy {
                it.dateTaken?.takeIf { d -> d > 0 } ?: it.dateAdded
            }
            MediaSort.LARGEST -> filtered.sortedByDescending { it.size }
        }
        val total = sorted.size
        val offset = query.offset.coerceAtLeast(0)
        val limit = query.limit.coerceIn(1, 100)
        val page = if (offset >= total) {
            emptyList()
        } else {
            sorted.subList(offset, minOf(total, offset + limit))
        }
        return MediaListResult(
            items = page,
            total = total,
            hasMore = offset + page.size < total,
            limitedAccess = access.limited,
        )
    }

    override suspend fun listBuckets(): List<MediaBucket> {
        return store
            .groupingBy { it.bucket ?: "Unknown" }
            .eachCount()
            .entries
            .map { MediaBucket(it.key, it.value) }
            .sortedByDescending { it.count }
    }

    override suspend fun getMedia(id: Long): MediaItem? {
        return store.firstOrNull { it.id == id }
    }

    override suspend fun thumbnailBytes(id: Long): ByteArray? {
        if (store.none { it.id == id }) return null
        // Minimal JPEG-looking bytes; tests assert content type + length.
        return byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) +
            "fake-thumbnail-$id".toByteArray()
    }

    override suspend fun openStream(id: Long): MediaStream? {
        val item = store.firstOrNull { it.id == id } ?: return null
        return MediaStream(
            stream = contentFor(item.size).inputStream(),
            mimeType = item.mimeType,
            size = item.size,
            name = item.name,
        )
    }

    override suspend fun deleteMedia(id: Long): MediaDeleteOutcome {
        val item = store.firstOrNull { it.id == id }
            ?: return MediaDeleteOutcome.NotFound
        if (id in refuseDeleteIds) {
            return MediaDeleteOutcome.NeedsConfirmation(
                "Android needs you to confirm this delete on the phone itself.",
            )
        }
        store.remove(item)
        return MediaDeleteOutcome.Deleted
    }
}
