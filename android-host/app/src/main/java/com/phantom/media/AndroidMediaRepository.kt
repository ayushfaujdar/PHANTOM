package com.phantom.media

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import androidx.core.content.ContextCompat
import com.phantom.server.MediaItem
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * [MediaRepository] backed by real Android APIs (MediaStore).
 *
 * Permission model:
 * - API 33+: READ_MEDIA_IMAGES / READ_MEDIA_VIDEO. On API 34+ the user
 *   may grant partial access instead (READ_MEDIA_VISUAL_USER_SELECTED),
 *   in which case MediaStore itself only returns the selected photos —
 *   the repository reports `limited = true` so the dashboard says so.
 * - API <= 32: READ_EXTERNAL_STORAGE covers both types.
 *
 * The MediaStore queries deliberately run without a SQL sort or LIMIT:
 * the two collections (images, videos) are merged and filtered in
 * memory, which keeps one code path for every filter combination and
 * avoids string-built SQL. A few thousand rows is trivial to walk.
 *
 * Nothing is cached across requests: every call re-reads MediaStore, so
 * a photo taken a minute ago shows up on the next refresh.
 */
class AndroidMediaRepository(private val context: Context) : MediaRepository {

    private val resolver get() = context.contentResolver

    override fun accessState(): MediaAccessState {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val images = ContextCompat.checkSelfPermission(
                context, Manifest.permission.READ_MEDIA_IMAGES,
            ) == PackageManager.PERMISSION_GRANTED
            val videos = ContextCompat.checkSelfPermission(
                context, Manifest.permission.READ_MEDIA_VIDEO,
            ) == PackageManager.PERMISSION_GRANTED
            val partial = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                !images && !videos &&
                ContextCompat.checkSelfPermission(
                    context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
                ) == PackageManager.PERMISSION_GRANTED
            // Partial access covers whichever types the user selected;
            // MediaStore enforces the selection, so both flags read true
            // (the visible set is limited, which `limited` reports).
            MediaAccessState(
                imagesAllowed = images || partial,
                videosAllowed = videos || partial,
                limited = partial,
            )
        } else {
            @Suppress("DEPRECATION")
            val granted = ContextCompat.checkSelfPermission(
                context, Manifest.permission.READ_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
            MediaAccessState(imagesAllowed = granted, videosAllowed = granted, limited = false)
        }
    }

    override suspend fun listMedia(query: MediaQuery): MediaListResult {
        val access = accessState()
        return withContext(Dispatchers.IO) {
            val includeImages = query.type != MediaType.VIDEO && access.imagesAllowed
            val includeVideos = query.type != MediaType.IMAGE && access.videosAllowed
            val all = ArrayList<MediaItem>(256)
            if (includeImages) all += queryCollection(
                uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                type = "image",
                includeDuration = false,
            )
            if (includeVideos) all += queryCollection(
                uri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                type = "video",
                includeDuration = true,
            )
            val filtered = all.asSequence()
                .filter { item ->
                    query.bucket == null || item.bucket == query.bucket
                }
                .filter { item ->
                    val effective = item.dateTaken?.takeIf { it > 0 } ?: item.dateAdded
                    (query.fromMs == null || effective >= query.fromMs) &&
                        (query.toMs == null || effective <= query.toMs)
                }
                .filter { item ->
                    query.search.isNullOrBlank() ||
                        item.name.contains(query.search, ignoreCase = true)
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
            MediaListResult(
                items = page,
                total = total,
                hasMore = offset + page.size < total,
                limitedAccess = access.limited,
            )
        }
    }

    override suspend fun listBuckets(): List<MediaBucket> {
        val access = accessState()
        return withContext(Dispatchers.IO) {
            val counts = linkedMapOf<String, Int>()
            fun tally(uri: android.net.Uri) {
                val projection = arrayOf(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
                resolver.query(uri, projection, null, null, null)?.use { cursor ->
                    val bucketIdx = cursor.getColumnIndex(
                        MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
                    )
                    while (cursor.moveToNext()) {
                        val bucket = if (bucketIdx >= 0) {
                            cursor.getString(bucketIdx)
                        } else {
                            null
                        } ?: "Unknown"
                        counts[bucket] = (counts[bucket] ?: 0) + 1
                    }
                }
            }
            if (access.imagesAllowed) tally(MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
            if (access.videosAllowed) tally(MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            counts.entries
                .map { MediaBucket(it.key, it.value) }
                .sortedByDescending { it.count }
        }
    }

    override suspend fun getMedia(id: Long): MediaItem? {
        return withContext(Dispatchers.IO) {
            queryCollection(
                uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                type = "image",
                includeDuration = false,
                idFilter = id,
            ).firstOrNull() ?: queryCollection(
                uri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                type = "video",
                includeDuration = true,
                idFilter = id,
            ).firstOrNull()
        }
    }

    override suspend fun thumbnailBytes(id: Long): ByteArray? {
        val item = getMedia(id) ?: return null
        return withContext(Dispatchers.IO) {
            try {
                val uri = ContentUris.withAppendedId(
                    if (item.type == "video") {
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    } else {
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    },
                    id,
                )
                val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    resolver.loadThumbnail(uri, Size(512, 512), null)
                } else {
                    @Suppress("DEPRECATION")
                    decodeScaledThumbnail(uri)
                } ?: return@withContext null
                ByteArrayOutputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
                    out.toByteArray()
                }
            } catch (_: Exception) {
                // Corrupt file, revoked access, or a file that vanished
                // between the list and the thumbnail request.
                null
            }
        }
    }

    override suspend fun openStream(id: Long): MediaStream? {
        val item = getMedia(id) ?: return null
        return withContext(Dispatchers.IO) {
            try {
                val uri = ContentUris.withAppendedId(
                    if (item.type == "video") {
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    } else {
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    },
                    id,
                )
                val stream = resolver.openInputStream(uri) ?: return@withContext null
                MediaStream(
                    stream = stream,
                    mimeType = item.mimeType,
                    size = item.size,
                    name = item.name,
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    override suspend fun deleteMedia(id: Long): MediaDeleteOutcome {
        val item = getMedia(id) ?: return MediaDeleteOutcome.NotFound
        return withContext(Dispatchers.IO) {
            try {
                val uri = ContentUris.withAppendedId(
                    if (item.type == "video") {
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    } else {
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    },
                    id,
                )
                val deleted = resolver.delete(uri, null, null)
                if (deleted > 0) {
                    MediaDeleteOutcome.Deleted
                } else {
                    MediaDeleteOutcome.Failed(
                        "Android reported the file as not deleted. " +
                            "It may already be gone, or another app owns it.",
                    )
                }
            } catch (e: android.app.RecoverableSecurityException) {
                // Android 11+: deleting media another app created needs
                // the user to confirm in a system dialog, which the
                // server cannot show (it has no Activity). The delete
                // did NOT happen — say so honestly.
                MediaDeleteOutcome.NeedsConfirmation(
                    "Android needs you to confirm this delete on the " +
                        "phone itself — the file is still there. " +
                        "Delete it from your gallery app.",
                )
            } catch (_: SecurityException) {
                MediaDeleteOutcome.NeedsConfirmation(
                    "Android refused this delete without an on-phone " +
                        "confirmation — the file is still there. Delete " +
                        "it from your gallery app.",
                )
            } catch (e: Exception) {
                MediaDeleteOutcome.Failed(e.message ?: "Delete failed.")
            }
        }
    }

    /**
     * One MediaStore collection (images or videos). When [idFilter] is set,
     * only that row is returned (used by [getMedia]).
     */
    private fun queryCollection(
        uri: android.net.Uri,
        type: String,
        includeDuration: Boolean,
        idFilter: Long? = null,
    ): List<MediaItem> {
        val projection = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
        )
        if (includeDuration) {
            projection += MediaStore.Video.VideoColumns.DURATION
        }
        val selection = idFilter?.let { "${MediaStore.MediaColumns._ID} = ?" }
        val selectionArgs = idFilter?.let { arrayOf(it.toString()) }
        val items = ArrayList<MediaItem>()
        resolver.query(uri, projection.toTypedArray(), selection, selectionArgs, null)
            ?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                val takenIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_TAKEN)
                val addedIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val widthIdx = cursor.getColumnIndex(MediaStore.MediaColumns.WIDTH)
                val heightIdx = cursor.getColumnIndex(MediaStore.MediaColumns.HEIGHT)
                val bucketIdx = cursor.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
                val relPathIdx = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                val durationIdx = if (includeDuration) {
                    cursor.getColumnIndex(MediaStore.Video.VideoColumns.DURATION)
                } else {
                    -1
                }
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIdx) ?: "unnamed"
                    val dateTaken = if (takenIdx >= 0) {
                        cursor.getLong(takenIdx).takeIf { it > 0 }
                    } else {
                        null
                    }
                    // DATE_ADDED is seconds since epoch; the API uses millis.
                    val dateAdded = cursor.getLong(addedIdx) * 1000
                    val relPath = if (relPathIdx >= 0) {
                        cursor.getString(relPathIdx)?.trimEnd('/')
                    } else {
                        null
                    }
                    items += MediaItem(
                        id = cursor.getLong(idIdx),
                        name = name,
                        mimeType = cursor.getString(mimeIdx) ?: "application/octet-stream",
                        type = type,
                        dateTaken = dateTaken,
                        dateAdded = dateAdded,
                        size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L,
                        width = if (widthIdx >= 0) {
                            cursor.getInt(widthIdx).takeIf { it > 0 }
                        } else {
                            null
                        },
                        height = if (heightIdx >= 0) {
                            cursor.getInt(heightIdx).takeIf { it > 0 }
                        } else {
                            null
                        },
                        durationMs = if (durationIdx >= 0) {
                            cursor.getLong(durationIdx).takeIf { it > 0 }
                        } else {
                            null
                        },
                        bucket = if (bucketIdx >= 0) cursor.getString(bucketIdx) else null,
                        path = if (!relPath.isNullOrEmpty()) "$relPath/$name" else name,
                    )
                }
            }
        return items
    }

    /**
     * API 28 fallback for thumbnails: decode the full image scaled down
     * instead of loadThumbnail (API 29+). Never used on the target phone
     * (API 36) but keeps minSdk 28 honest.
     */
    @Suppress("DEPRECATION")
    private fun decodeScaledThumbnail(uri: android.net.Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val largest = maxOf(bounds.outWidth, bounds.outHeight)
        if (largest <= 0) return null
        var sampleSize = 1
        while (largest / sampleSize > 512) sampleSize *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        }
    }
}
