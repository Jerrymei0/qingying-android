package com.qingying.media.data

import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import com.qingying.media.model.MediaAsset
import com.qingying.media.model.MediaKind
import com.qingying.media.model.MetadataDates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

class MediaRepository(private val context: Context) {
    private val resolver get() = context.contentResolver

    suspend fun gallery(): List<MediaAsset> = withContext(Dispatchers.IO) {
        val columns = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.Files.FileColumns.MEDIA_TYPE,
            MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.WIDTH, MediaStore.MediaColumns.HEIGHT,
            MediaStore.MediaColumns.DURATION, MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.ORIENTATION, MediaStore.MediaColumns.VOLUME_NAME,
        )
        val result = ArrayList<MediaAsset>()
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val selection = "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (?,?) AND " +
            "${MediaStore.MediaColumns.IS_PENDING}=0 AND ${MediaStore.MediaColumns.IS_TRASHED}=0"
        resolver.query(collection, columns, selection, arrayOf(
            MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString(),
            MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString()), null)?.use { cursor ->
            while (cursor.moveToNext()) {
                if (result.size % 128 == 0) coroutineContext.ensureActive()
                val id = cursor.long(MediaStore.MediaColumns._ID)
                val kind = if (cursor.long(MediaStore.Files.FileColumns.MEDIA_TYPE) ==
                    MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toLong()) MediaKind.IMAGE else MediaKind.VIDEO
                val volume = cursor.text(MediaStore.MediaColumns.VOLUME_NAME).ifBlank { MediaStore.VOLUME_EXTERNAL_PRIMARY }
                val base = if (kind == MediaKind.IMAGE) MediaStore.Images.Media.getContentUri(volume)
                           else MediaStore.Video.Media.getContentUri(volume)
                var width = cursor.long(MediaStore.MediaColumns.WIDTH).toInt()
                var height = cursor.long(MediaStore.MediaColumns.HEIGHT).toInt()
                if (cursor.long(MediaStore.MediaColumns.ORIENTATION) % 180L == 90L) {
                    val previous = width; width = height; height = previous
                }
                result += MediaAsset(
                    uri = ContentUris.withAppendedId(base, id).toString(),
                    name = cursor.text(MediaStore.MediaColumns.DISPLAY_NAME).ifBlank { "素材-$id" },
                    kind = kind, width = width, height = height,
                    durationMs = cursor.long(MediaStore.MediaColumns.DURATION),
                    dateTakenMs = cursor.long(MediaStore.MediaColumns.DATE_TAKEN),
                    dateModifiedMs = cursor.long(MediaStore.MediaColumns.DATE_MODIFIED) * 1000,
                    dateAddedMs = cursor.long(MediaStore.MediaColumns.DATE_ADDED) * 1000,
                    mimeType = cursor.text(MediaStore.MediaColumns.MIME_TYPE),
                    sizeBytes = cursor.long(MediaStore.MediaColumns.SIZE),
                    album = cursor.text(MediaStore.MediaColumns.RELATIVE_PATH).trimEnd('/').ifBlank { "其他相册" },
                )
            }
        }
        result
    }

    suspend fun inspect(uri: Uri): MediaAsset = withContext(Dispatchers.IO) {
        var name = uri.lastPathSegment ?: "导入素材"
        var size = 0L
        var modified = 0L
        resolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                name = cursor.text(OpenableColumns.DISPLAY_NAME).ifBlank { name }
                size = cursor.long(OpenableColumns.SIZE)
                modified = cursor.long(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                if (modified == 0L) modified = cursor.long(MediaStore.MediaColumns.DATE_MODIFIED) * 1000
            }
        }
        val mime = resolver.getType(uri).orEmpty()
        var width = 0
        var height = 0
        var duration = 0L
        var taken = 0L
        var rotation = 0
        var kind = if (mime.startsWith("image/")) MediaKind.IMAGE else MediaKind.VIDEO
        if (kind == MediaKind.IMAGE) {
            resolver.openInputStream(uri)?.use { stream ->
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeStream(stream, null, bounds)
                width = bounds.outWidth.coerceAtLeast(0); height = bounds.outHeight.coerceAtLeast(0)
            }
            runCatching {
                resolver.openInputStream(uri)?.use { stream ->
                    val exif = ExifInterface(stream)
                    taken = MetadataDates.exif(exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL),
                        exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL),
                        exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL))
                    rotation = exif.rotationDegrees
                }
            }
        } else {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                val date = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
                taken = MetadataDates.video(date)
            } catch (_: RuntimeException) {
                // Separate DASH audio/video files can lack retriever metadata.
                // Use the extractor below to identify their actual tracks.
            } finally { retriever.release() }
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, uri, null)
                var hasVideo = false
                var hasAudio = false
                for (index in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(index)
                    val trackMime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (trackMime.startsWith("video/")) {
                        hasVideo = true
                        if (width <= 0) width = format.intOrZero(MediaFormat.KEY_WIDTH)
                        if (height <= 0) height = format.intOrZero(MediaFormat.KEY_HEIGHT)
                        if (duration == 0L && format.containsKey(MediaFormat.KEY_DURATION))
                            duration = format.getLong(MediaFormat.KEY_DURATION) / 1000
                    }
                    if (trackMime.startsWith("audio/")) {
                        hasAudio = true
                        if (duration == 0L && format.containsKey(MediaFormat.KEY_DURATION))
                            duration = format.getLong(MediaFormat.KEY_DURATION) / 1000
                    }
                }
                require(hasVideo || hasAudio) { "没有可读取的音视频轨道，文件可能不完整或受保护。" }
                kind = if (hasVideo) MediaKind.VIDEO else MediaKind.AUDIO
            } finally { extractor.release() }
        }
        if (rotation.mod(180) == 90) { val previous = width; width = height; height = previous }
        require(kind == MediaKind.AUDIO || (width > 0 && height > 0)) { "无法读取素材尺寸，请选择完整的本地媒体文件。" }
        MediaAsset(uri.toString(), name, kind, width, height, duration, taken, modified,
            System.currentTimeMillis(), mime, size, "文件导入")
    }

    fun exists(uri: String): Boolean = runCatching {
        resolver.openAssetFileDescriptor(Uri.parse(uri), "r")?.use { true } ?: false
    }.getOrDefault(false)

    private fun Cursor.text(column: String): String {
        val index = getColumnIndex(column)
        return if (index >= 0 && !isNull(index)) getString(index).orEmpty() else ""
    }
    private fun Cursor.long(column: String): Long {
        val index = getColumnIndex(column)
        return if (index >= 0 && !isNull(index)) runCatching { getLong(index) }.getOrDefault(0L) else 0L
    }
    private fun MediaFormat.intOrZero(key: String) = if (containsKey(key)) getInteger(key) else 0
}
