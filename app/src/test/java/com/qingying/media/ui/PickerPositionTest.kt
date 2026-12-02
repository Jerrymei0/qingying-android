package com.qingying.media.ui

import com.qingying.media.model.AssetFilter
import com.qingying.media.model.MediaAsset
import com.qingying.media.model.MediaKind
import com.qingying.media.model.PickerBookmark
import com.qingying.media.model.SortMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class PickerPositionTest {
    private fun asset(id: String, added: Long, modified: Long = added) = MediaAsset(
        uri = "content://media/$id", name = "$id.jpg", kind = MediaKind.IMAGE,
        dateAddedMs = added, dateModifiedMs = modified,
    )

    private fun bookmark(uri: String, time: Long, index: Int) = PickerBookmark(uri, time, index, 17, "scope")

    @Test fun newlyAddedItemsDoNotShiftTheSavedAsset() {
        val old = asset("old", 100)
        val assets = listOf(asset("new", 300), asset("middle", 200), old)
        assertEquals(2, pickerRestoreIndex(assets, bookmark(old.uri, 100, 1), SortMode.ADDED))
    }

    @Test fun recycledAnchorRestoresItsDateNeighbourhoodInsteadOfItsOldIndex() {
        val assets = listOf(asset("new", 900), asset("near-new", 504), asset("near-old", 490), asset("older", 100))
        assertEquals(1, pickerRestoreIndex(assets, bookmark("gone", 500, 3), SortMode.ADDED))
    }

    @Test fun equalDatesPreferThePreviousVisualNeighbour() {
        val assets = listOf(asset("a", 200), asset("b", 100), asset("c", 100), asset("d", 100))
        assertEquals(2, pickerRestoreIndex(assets, bookmark("gone", 100, 2), SortMode.ADDED))
    }

    @Test fun restoredDateUsesTheCurrentlySelectedTimeField() {
        val assets = listOf(asset("a", 900, 100), asset("b", 100, 500))
        assertEquals(1, pickerRestoreIndex(assets, bookmark("gone", 505, 0), SortMode.MODIFIED))
    }

    @Test fun missingTimesUseClampedIndexAndEmptyLibraryIsSafe() {
        assertEquals(1, pickerRestoreIndex(listOf(asset("a", 0), asset("b", 0)), bookmark("gone", 0, 99), SortMode.ADDED))
        assertEquals(0, pickerRestoreIndex(emptyList(), bookmark("gone", 100, 99), SortMode.ADDED))
    }

    @Test fun scopeIsStableForFolderSetsAndChangesForDifferentFilters() {
        val first = pickerScope(SortMode.ADDED, true, AssetFilter.ALL, linkedSetOf("Camera", "Pictures"))
        assertEquals(first, pickerScope(SortMode.ADDED, true, AssetFilter.ALL, linkedSetOf("Pictures", "Camera")))
        assertNotEquals(first, pickerScope(SortMode.ADDED, true, AssetFilter.IMAGES, setOf("Camera", "Pictures")))
        assertNotEquals(
            pickerScope(SortMode.ADDED, true, AssetFilter.ALL, setOf("ab", "c")),
            pickerScope(SortMode.ADDED, true, AssetFilter.ALL, setOf("a", "bc")),
        )
    }
}
