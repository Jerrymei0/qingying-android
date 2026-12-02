package com.qingying.media.data

import android.content.Context
import com.qingying.media.model.*
import org.json.JSONObject

/** Gallery choices and the visible anchor survive both closing the picker and app restarts. */
internal class GalleryPreferences(context: Context) {
    private val preferences = context.getSharedPreferences("gallery", Context.MODE_PRIVATE)

    fun initialState(): MediaUiState = MediaUiState(
        sortMode = runCatching { SortMode.valueOf(preferences.getString("sort", "ADDED")!!) }.getOrDefault(SortMode.ADDED),
        descending = preferences.getBoolean("descending", true),
        filter = runCatching { AssetFilter.valueOf(preferences.getString("filter", "ALL")!!) }.getOrDefault(AssetFilter.ALL),
        selectedAlbums = preferences.getStringSet("albums", emptySet()).orEmpty().toSet(),
        pickerBookmark = runCatching {
            val text = preferences.getString("bookmark", null) ?: return@runCatching null
            val json = JSONObject(text)
            PickerBookmark(json.getString("uri"), json.getLong("time"),
                json.getInt("index").coerceAtLeast(0), json.getInt("offset").coerceAtLeast(0), json.getString("scope"))
        }.getOrNull(),
    )

    fun saveOptions(state: MediaUiState) {
        preferences.edit().putString("sort", state.sortMode.name).putBoolean("descending", state.descending)
            .putString("filter", state.filter.name).putStringSet("albums", state.selectedAlbums.toSet()).apply()
    }

    fun saveBookmark(bookmark: PickerBookmark) {
        preferences.edit().putString("bookmark", JSONObject().put("uri", bookmark.uri)
            .put("time", bookmark.timestampMs).put("index", bookmark.index).put("offset", bookmark.offsetPx)
            .put("scope", bookmark.scope).toString()).apply()
    }
}
