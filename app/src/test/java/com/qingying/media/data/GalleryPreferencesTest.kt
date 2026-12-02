package com.qingying.media.data

import android.content.Context
import com.qingying.media.model.AssetFilter
import com.qingying.media.model.MediaUiState
import com.qingying.media.model.PickerBookmark
import com.qingying.media.model.SortMode
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class GalleryPreferencesTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val preferences get() = context.getSharedPreferences("gallery", Context.MODE_PRIVATE)

    @Before fun clearStoredGalleryState() {
        preferences.edit().clear().commit()
    }

    @Test fun freshInstallationUsesAllFoldersAndAddedTimeDescending() {
        val restored = GalleryPreferences(context).initialState()
        assertEquals(SortMode.ADDED, restored.sortMode)
        assertTrue(restored.descending)
        assertEquals(AssetFilter.ALL, restored.filter)
        assertTrue(restored.selectedAlbums.isEmpty())
        assertNull(restored.pickerBookmark)
    }

    @Test fun reopeningRestoresSortDirectionMediaFilterAndEverySelectedFolder() {
        GalleryPreferences(context).saveOptions(MediaUiState(
            sortMode = SortMode.MODIFIED,
            descending = false,
            filter = AssetFilter.VIDEOS,
            selectedAlbums = setOf("DCIM/Camera", "Pictures/Download"),
        ))
        val restored = GalleryPreferences(context).initialState()
        assertEquals(SortMode.MODIFIED, restored.sortMode)
        assertFalse(restored.descending)
        assertEquals(AssetFilter.VIDEOS, restored.filter)
        assertEquals(setOf("DCIM/Camera", "Pictures/Download"), restored.selectedAlbums)
    }

    @Test fun reopeningRestoresTheExactVisibleBookmark() {
        val bookmark = PickerBookmark("content://media/external/images/media/1120",
            1_795_180_000_000L, 1428, 37, "ADDED|true|ALL|Camera;Download")
        GalleryPreferences(context).saveBookmark(bookmark)
        assertEquals(bookmark, GalleryPreferences(context).initialState().pickerBookmark)
    }

    @Test fun changingFolderAndSortOptionsDoesNotEraseTheBookmark() {
        val storage = GalleryPreferences(context)
        val bookmark = PickerBookmark("content://media/video/8", 12345L, 88, 91, "old-scope")
        storage.saveBookmark(bookmark)
        storage.saveOptions(MediaUiState(sortMode = SortMode.TAKEN,
            filter = AssetFilter.IMAGES, selectedAlbums = setOf("New folder")))
        val restored = GalleryPreferences(context).initialState()
        assertEquals(bookmark, restored.pickerBookmark)
        assertEquals(SortMode.TAKEN, restored.sortMode)
        assertEquals(AssetFilter.IMAGES, restored.filter)
        assertEquals(setOf("New folder"), restored.selectedAlbums)
    }

    @Test fun malformedAndIncompleteBookmarksAreIgnoredWithoutLosingOptions() {
        val storage = GalleryPreferences(context)
        storage.saveOptions(MediaUiState(sortMode = SortMode.MODIFIED,
            selectedAlbums = setOf("Camera")))
        listOf("not JSON", "{}", "{\"uri\":\"content://media/8\",\"time\":5}",
            "{\"uri\":\"content://media/8\",\"time\":\"bad\",\"index\":1,\"offset\":0,\"scope\":\"x\"}")
            .forEach { damaged ->
                preferences.edit().putString("bookmark", damaged).commit()
                val restored = GalleryPreferences(context).initialState()
                assertNull("Malformed bookmark must be discarded: $damaged", restored.pickerBookmark)
                assertEquals(SortMode.MODIFIED, restored.sortMode)
                assertEquals(setOf("Camera"), restored.selectedAlbums)
            }
    }

    @Test fun invalidStoredEnumsUseSafeDefaults() {
        preferences.edit().putString("sort", "REMOVED_SORT")
            .putString("filter", "REMOVED_FILTER").commit()
        val restored = GalleryPreferences(context).initialState()
        assertEquals(SortMode.ADDED, restored.sortMode)
        assertEquals(AssetFilter.ALL, restored.filter)
    }

    @Test fun storedNegativeScrollCoordinatesAreClamped() {
        preferences.edit().putString("bookmark",
            "{\"uri\":\"content://media/8\",\"time\":55,\"index\":-42,\"offset\":-16,\"scope\":\"x\"}")
            .commit()
        val restored = GalleryPreferences(context).initialState().pickerBookmark!!
        assertEquals("content://media/8", restored.uri)
        assertEquals(55L, restored.timestampMs)
        assertEquals(0, restored.index)
        assertEquals(0, restored.offsetPx)
        assertEquals("x", restored.scope)
    }
}
