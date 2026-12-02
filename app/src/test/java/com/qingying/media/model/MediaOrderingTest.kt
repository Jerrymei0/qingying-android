package com.qingying.media.model

import org.junit.Assert.*
import org.junit.Test

class MediaOrderingTest {
    private fun asset(name: String, kind: MediaKind, taken: Long, modified: Long, added: Long) =
        MediaAsset("content://fixture/$name", name, kind, dateTakenMs = taken,
            dateModifiedMs = modified, dateAddedMs = added)

    @Test fun togetherSavedPhotoAndVideoStayTogetherWithAddedSort() {
        val video = asset("video", MediaKind.VIDEO, 100, 900, 3000)
        val screenshot = asset("photo", MediaKind.IMAGE, 0, 910, 3001)
        val old = asset("older", MediaKind.VIDEO, 5000, 5000, 1000)
        assertEquals(listOf(screenshot, video, old), MediaOrdering.sort(listOf(video, old, screenshot), SortMode.ADDED, true))
        assertEquals(old, MediaOrdering.sort(listOf(video, old, screenshot), SortMode.TAKEN, true).first())
    }

    @Test fun noShotDateFallsBackToAddedWithoutInventingCaptureTime() {
        val photo = asset("screen", MediaKind.IMAGE, 0, 100, 200)
        assertEquals(200L, MediaOrdering.timestamp(photo, SortMode.TAKEN))
        assertEquals(0L, photo.dateTakenMs)
    }

    @Test fun modifiedAndAddedAreIndependentAndBothDirectionsWork() {
        val first = asset("a", MediaKind.IMAGE, 10, 100, 900)
        val second = asset("b", MediaKind.VIDEO, 20, 200, 800)
        assertEquals(listOf(second, first), MediaOrdering.sort(listOf(first, second), SortMode.MODIFIED, true))
        assertEquals(listOf(first, second), MediaOrdering.sort(listOf(first, second), SortMode.ADDED, true))
        assertEquals(listOf(first, second), MediaOrdering.sort(listOf(first, second), SortMode.MODIFIED, false))
    }

    @Test fun photoDurationAndTimestampValidation() {
        assertEquals(1250L, MediaInput.photoDurationMs("1.25"))
        assertEquals(100L, MediaInput.photoDurationMs("0.1"))
        assertNull(MediaInput.photoDurationMs("0"))
        assertNull(MediaInput.photoDurationMs("NaN"))
        assertNull(MediaInput.photoDurationMs("3601"))
        assertEquals(2_700_000L, MediaInput.timeMs("00:45:00"))
        assertEquals(1500L, MediaInput.timeMs("1.5"))
        assertNull(MediaInput.timeMs("00:70:00"))
        assertNull(MediaInput.timeMs("-1"))
    }
}
