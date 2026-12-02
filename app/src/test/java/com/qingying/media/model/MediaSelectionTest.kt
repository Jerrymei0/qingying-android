package com.qingying.media.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Picker drafts keep tap order independently of the current gallery presentation. */
class MediaSelectionTest {
    private fun asset(name: String, kind: MediaKind = MediaKind.IMAGE, album: String = "Camera") =
        MediaAsset("content://fixture/$name", name, kind, width = 320, height = 180, album = album)

    @Test fun selectionUsesTapOrderAcrossPhotosAndVideos() {
        var selected = emptyList<String>()
        selected = MediaSelection.toggle(selected, "video")
        selected = MediaSelection.toggle(selected, "photo-b")
        selected = MediaSelection.toggle(selected, "photo-a")
        assertEquals(listOf("video", "photo-b", "photo-a"), selected)
    }

    @Test fun deselectThenReselectAppendsToTheEnd() {
        val selected = listOf("first", "second", "third")
        val deselected = MediaSelection.toggle(selected, "second")
        assertEquals(listOf("first", "third"), deselected)
        assertEquals(listOf("first", "third", "second"), MediaSelection.toggle(deselected, "second"))
    }

    @Test fun togglingDoesNotMutateAnExistingDraftAndDoesNotKeepDuplicates() {
        val input = mutableListOf("first", "first", "second")
        val before = input.toList()
        assertEquals(listOf("first", "second", "third"), MediaSelection.toggle(input, "third"))
        assertEquals(before, input)
        assertEquals(listOf("second"), MediaSelection.toggle(input, "first"))
        assertEquals(before, input)
    }

    @Test fun confirmationResolvesInSelectionOrderEvenAfterGalleryOrderChanges() {
        val photo = asset("photo")
        val video = asset("video", MediaKind.VIDEO)
        val selection = listOf(video.uri, photo.uri)
        assertEquals(listOf(video, photo), MediaSelection.resolve(selection, listOf(photo, video)))
        assertEquals(listOf(video, photo), MediaSelection.resolve(selection, listOf(video, photo)))
    }

    @Test fun fullCatalogKeepsHiddenAlbumSelectionsButDropsUnavailableItems() {
        val camera = asset("camera", album = "Camera")
        val download = asset("download", MediaKind.VIDEO, "Download")
        val fullCatalog = listOf(camera, download)
        // Only Camera may currently be visible, while the earlier Download tap
        // must remain part of the draft when confirmed from the full catalog.
        val selection = listOf(download.uri, "content://fixture/deleted", camera.uri)
        assertEquals(listOf(download, camera), MediaSelection.resolve(selection, fullCatalog))
    }

    @Test fun resolvingIsImmutableAndDeduplicatesDraftUris() {
        val photo = asset("photo")
        val video = asset("video", MediaKind.VIDEO)
        val draft = mutableListOf(photo.uri, photo.uri, video.uri)
        val catalog = mutableListOf(video, photo)
        assertEquals(listOf(photo, video), MediaSelection.resolve(draft, catalog))
        assertEquals(listOf(photo.uri, photo.uri, video.uri), draft)
        assertEquals(listOf(video, photo), catalog)
    }

    @Test fun phonesUseFourColumnsAndWideTabletsCanShowMore() {
        listOf(320f, 360f, 411f, 599f).forEach { width ->
            assertEquals("Phone width $width must use four thumbnails per row", 4, MediaSelection.columns(width))
        }
        assertTrue(MediaSelection.columns(840f) >= 4)
        assertTrue(MediaSelection.columns(1200f) > 4)
    }
}
