package com.qingying.media.model

import java.util.UUID
import com.qingying.media.data.RecoveryEntry

enum class MediaKind { IMAGE, VIDEO, AUDIO }
enum class SortMode { TAKEN, MODIFIED, ADDED }
enum class AssetFilter { ALL, IMAGES, VIDEOS }
enum class ExportMode { TRANSCODE, CUT, MONTAGE }
enum class FillMode { BLUR, BLACK, CROP }
enum class CanvasBasis { VIDEO, PHOTO, ALL }

data class PickerBookmark(val uri: String, val timestampMs: Long, val index: Int,
    val offsetPx: Int, val scope: String)

data class MediaAsset(
    val uri: String,
    val name: String,
    val kind: MediaKind,
    val width: Int = 0,
    val height: Int = 0,
    val durationMs: Long = 0,
    val dateTakenMs: Long = 0,
    val dateModifiedMs: Long = 0,
    val dateAddedMs: Long = 0,
    val mimeType: String = "",
    val sizeBytes: Long = 0,
    val album: String = "",
)

data class TimelineClip(
    val id: String = UUID.randomUUID().toString(),
    val asset: MediaAsset,
    val imageDurationMs: Long = 3000,
)

data class ExportRequest(
    val mode: ExportMode,
    val clips: List<TimelineClip> = emptyList(),
    val source: MediaAsset? = null,
    val targetShortEdge: Int = 0,
    val startMs: Long = 0,
    val endMs: Long = 0,
    val preciseCut: Boolean = false,
    val fillMode: FillMode = FillMode.BLUR,
    val trashSources: Boolean = false,
    val canvasBasis: CanvasBasis = CanvasBasis.VIDEO,
    val canvasScalePercent: Int = 100,
)

data class ExportState(
    val running: Boolean = false,
    val progress: Float = 0f,
    val message: String = "",
    val outputUri: String? = null,
    val error: String? = null,
    val sourceUrisToTrash: List<String> = emptyList(),
)

data class MediaUiState(
    val assets: List<MediaAsset> = emptyList(),
    val allAssets: List<MediaAsset> = emptyList(),
    val loading: Boolean = false,
    val permissionGranted: Boolean = false,
    val partialAccess: Boolean = false,
    val sortMode: SortMode = SortMode.ADDED,
    val descending: Boolean = true,
    val filter: AssetFilter = AssetFilter.ALL,
    val album: String? = null,
    val selectedAlbums: Set<String> = emptySet(),
    val albums: List<String> = emptyList(),
    val pickerBookmark: PickerBookmark? = null,
    val selected: MediaAsset? = null,
    val timeline: List<TimelineClip> = emptyList(),
    val defaultPhotoSeconds: String = "3",
    val export: ExportState = ExportState(),
    val notice: String? = null,
    val recoveryEntries: List<RecoveryEntry> = emptyList(),
    val recoveryBusy: Boolean = false,
    val recoveryMessage: String? = null,
)

object GalleryFiltering {
    fun filter(assets: List<MediaAsset>, albums: Set<String>, kind: AssetFilter): List<MediaAsset> =
        assets.filter { asset -> (albums.isEmpty() || asset.album in albums) && when (kind) {
            AssetFilter.ALL -> true
            AssetFilter.IMAGES -> asset.kind == MediaKind.IMAGE
            AssetFilter.VIDEOS -> asset.kind == MediaKind.VIDEO
        } }
}

/** A picker's draft is independent of timeline edits and current gallery filters. */
object MediaSelection {
    fun toggle(current: List<String>, uri: String): List<String> {
        val unique = current.filter { it.isNotBlank() }.distinct()
        if (uri.isBlank()) return unique
        return if (uri in unique) unique.filterNot { it == uri } else unique + uri
    }

    fun resolve(selection: List<String>, assets: List<MediaAsset>): List<MediaAsset> {
        val available = assets.associateBy { it.uri }
        return selection.distinct().mapNotNull { available[it] }
    }

    fun columns(widthDp: Float): Int =
        if (widthDp < 600f || !widthDp.isFinite()) 4 else (widthDp / 90).toInt().coerceIn(4, 12)
}

/** All timestamps use milliseconds. MediaStore taken is ms; added/modified are seconds. */
object MediaOrdering {
    fun timestamp(asset: MediaAsset, mode: SortMode): Long = when (mode) {
        SortMode.TAKEN -> asset.dateTakenMs.takeIf { it > 0 }
            ?: asset.dateAddedMs.takeIf { it > 0 } ?: asset.dateModifiedMs
        SortMode.MODIFIED -> asset.dateModifiedMs.takeIf { it > 0 } ?: asset.dateAddedMs
        SortMode.ADDED -> asset.dateAddedMs.takeIf { it > 0 } ?: asset.dateModifiedMs
    }

    fun sort(assets: List<MediaAsset>, mode: SortMode, descending: Boolean): List<MediaAsset> {
        val byTime = compareBy<MediaAsset> { timestamp(it, mode) }
        return assets.sortedWith((if (descending) byTime.reversed() else byTime)
            .thenBy { it.name.lowercase() }.thenBy { it.uri })
    }
}

object MediaInput {
    fun photoDurationMs(text: String): Long? {
        val seconds = text.trim().toDoubleOrNull() ?: return null
        if (!seconds.isFinite() || seconds < 0.1 || seconds > 3600) return null
        return kotlin.math.round(seconds * 1000).toLong()
    }

    fun timeMs(text: String): Long? {
        val parts = text.trim().split(':')
        if (parts.size !in 1..3) return null
        var total = 0.0
        parts.forEachIndexed { index, part ->
            val value = part.toDoubleOrNull() ?: return null
            if (!value.isFinite() || value < 0 || (index > 0 && value >= 60)) return null
            total = total * 60 + value
        }
        if (!total.isFinite() || total > Long.MAX_VALUE / 1000.0) return null
        return kotlin.math.round(total * 1000).toLong()
    }
}
