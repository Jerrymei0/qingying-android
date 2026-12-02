package com.qingying.media.ui

import com.qingying.media.model.AssetFilter
import com.qingying.media.model.MediaAsset
import com.qingying.media.model.MediaOrdering
import com.qingying.media.model.PickerBookmark
import com.qingying.media.model.SortMode
import kotlin.math.abs

/** Folder order must not change the identity of an otherwise identical gallery. */
internal fun pickerScope(
    sortMode: SortMode,
    descending: Boolean,
    filter: AssetFilter,
    albums: Set<String>,
): String = buildString {
    append(sortMode.name).append('|').append(descending).append('|').append(filter.name).append('|')
    albums.sorted().forEach { append(it.length).append(':').append(it) }
}

/** Prefer the exact item, then its date neighbourhood if originals were recycled. */
internal fun pickerRestoreIndex(assets: List<MediaAsset>, bookmark: PickerBookmark, mode: SortMode): Int {
    if (assets.isEmpty()) return 0
    val exact = assets.indexOfFirst { it.uri == bookmark.uri }
    if (exact >= 0) return exact
    if (bookmark.timestampMs > 0) {
        val nearest = assets.indices.filter { MediaOrdering.timestamp(assets[it], mode) > 0 }
            .minWithOrNull(compareBy<Int> {
                abs(MediaOrdering.timestamp(assets[it], mode) - bookmark.timestampMs)
            }.thenBy { abs(it.toLong() - bookmark.index.toLong()) })
        if (nearest != null) return nearest
    }
    return bookmark.index.coerceIn(0, assets.lastIndex)
}
