package com.qingying.media.model

import org.junit.Assert.assertEquals
import org.junit.Test

class GalleryFilteringTest {
    private val cameraImage = asset("camera-photo", "Camera", MediaKind.IMAGE)
    private val cameraVideo = asset("camera-video", "Camera", MediaKind.VIDEO)
    private val downloadImage = asset("download-photo", "Download", MediaKind.IMAGE)
    private val downloadVideo = asset("download-video", "Download", MediaKind.VIDEO)
    private val screenshot = asset("screen-photo", "Screenshots", MediaKind.IMAGE)
    private val assets = listOf(cameraImage, downloadVideo, screenshot, cameraVideo, downloadImage)

    @Test fun selectedFoldersFormAUnionAndKeepTheGalleryOrder() {
        assertEquals(listOf(cameraImage, downloadVideo, cameraVideo, downloadImage),
            GalleryFiltering.filter(assets, setOf("Camera", "Download"), AssetFilter.ALL))
    }

    @Test fun noFolderSelectionMeansAllFolders() {
        assertEquals(assets, GalleryFiltering.filter(assets, emptySet(), AssetFilter.ALL))
    }

    @Test fun photoFilterIsAppliedInsideTheSelectedFolders() {
        assertEquals(listOf(cameraImage, downloadImage),
            GalleryFiltering.filter(assets, setOf("Camera", "Download"), AssetFilter.IMAGES))
    }

    @Test fun videoFilterIsAppliedInsideTheSelectedFolders() {
        assertEquals(listOf(downloadVideo, cameraVideo),
            GalleryFiltering.filter(assets, setOf("Camera", "Download"), AssetFilter.VIDEOS))
    }

    @Test fun selectingSeveralFoldersDoesNotRepeatMedia() {
        val filtered = GalleryFiltering.filter(assets,
            setOf("Camera", "Download", "Screenshots"), AssetFilter.ALL)
        assertEquals(assets.size, filtered.size)
        assertEquals(filtered.size, filtered.map { it.uri }.distinct().size)
    }

    @Test fun missingSelectedFolderDoesNotExposeOtherFolders() {
        assertEquals(emptyList<MediaAsset>(),
            GalleryFiltering.filter(assets, setOf("Removed folder"), AssetFilter.ALL))
    }

    private fun asset(id: String, folder: String, kind: MediaKind) =
        MediaAsset("content://media/$id", id, kind, album = folder)
}
