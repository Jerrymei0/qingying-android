package com.qingying.media.engine

import com.qingying.media.model.CanvasBasis
import com.qingying.media.model.MediaAsset
import com.qingying.media.model.MediaKind
import com.qingying.media.model.TimelineClip
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaLayoutTest {
    private fun clip(width: Int, height: Int, image: Boolean = false) = TimelineClip(
        asset = MediaAsset("content://test/$width-$height", "fixture", if (image) MediaKind.IMAGE else MediaKind.VIDEO,
            width = width, height = height, durationMs = if (image) 0 else 1000))

    @Test fun largestUsesWholeVideoFrameAndIgnoresLargerPhotos() {
        assertEquals(VideoSize(3840, 2160), MediaLayout.largest(listOf(clip(1080, 1920), clip(3840, 2160))))
        assertEquals(VideoSize(1920, 1080), MediaLayout.largest(listOf(clip(1920, 1080), clip(2160, 3840, true))))
    }

    @Test fun suppliedMixedMediaUsesLargestVideoWithoutPhotoUpscaling() {
        val clips = listOf(clip(1080, 1234, true), clip(480, 840), clip(852, 480))
        assertEquals(VideoSize(852, 480), MediaLayout.largest(clips))
        assertEquals(VideoSize(852, 480), MediaLayout.largest(clips + clip(5000, 4000, true)))
    }

    @Test fun explicitMontageResolutionNeverUpscalesVideoCanvas() {
        val clips = listOf(clip(5000, 4000, true), clip(852, 480))
        assertEquals(VideoSize(852, 480), MediaLayout.largest(clips, 1080))
        assertEquals(VideoSize(852, 480), MediaLayout.largest(clips, 2160))
        assertEquals(VideoSize(854, 480), MediaLayout.largest(listOf(clip(1920, 1080)), 480))
    }

    @Test fun photoOnlyUsesLargestPhotoAtItsActualSize() {
        val clips = listOf(clip(1920, 1080, true), clip(4000, 5000, true))
        assertEquals(VideoSize(4000, 5000), MediaLayout.largest(clips))
        assertEquals(VideoSize(2160, 2700), MediaLayout.largest(clips, 2160))
    }

    @Test fun smallPhotoOnlyCanvasIsNeverUpscaled() {
        val clips = listOf(clip(320, 180, true), clip(180, 320, true))
        assertEquals(VideoSize(320, 180), MediaLayout.largest(clips))
        assertEquals(VideoSize(320, 180), MediaLayout.largest(clips, 1080))
    }

    @Test fun unreadableVideoDimensionsDoNotFallBackToLargePhotograph() {
        val clips = listOf(clip(0, 0), clip(4000, 5000, true))
        org.junit.Assert.assertThrows(IllegalStateException::class.java) { MediaLayout.largest(clips) }
    }

    @Test fun equalAreaUsesFirstPosition() {
        assertEquals(VideoSize(1080, 1920), MediaLayout.largest(listOf(clip(1080, 1920), clip(1920, 1080))))
    }

    @Test fun portraitShortEdgeAndNoUpscalingForTranscode() {
        assertEquals(VideoSize(480, 854), MediaLayout.resize(VideoSize(1080, 1920), 480))
        assertEquals(VideoSize(320, 180), MediaLayout.resize(VideoSize(320, 180), 480, false))
    }

    @Test fun photoDurationIsMillisecondsAndRepeatedClipsCount() {
        val photo = clip(320, 180, true).copy(imageDurationMs = 1250)
        assertEquals(3500L, MediaLayout.expectedDurationMs(listOf(photo, clip(320, 180), photo)))
    }

    @Test fun chosenPhotoCanvasCanBeReducedToHalfOfBothDimensions() {
        val clips = listOf(clip(852, 480), clip(5000, 4000, true), clip(1080, 1234, true))
        assertEquals(VideoSize(5000, 4000), MediaLayout.canvas(clips, CanvasBasis.PHOTO))
        assertEquals(VideoSize(2500, 2000), MediaLayout.canvas(clips, CanvasBasis.PHOTO, 50))
        assertEquals(VideoSize(852, 480), MediaLayout.canvas(clips, CanvasBasis.VIDEO))
    }

    @Test fun allMediaBasisComparesPhotosAndVideosTogether() {
        val clips = listOf(clip(3840, 2160), clip(2160, 3840, true), clip(1280, 720))
        assertEquals(VideoSize(3840, 2160), MediaLayout.canvas(clips, CanvasBasis.ALL))
        assertEquals(VideoSize(2160, 3840), MediaLayout.canvas(clips.reversed(), CanvasBasis.ALL))
    }

    @Test fun absentChosenTypeFallsBackToTheAvailableVisualType() {
        assertEquals(VideoSize(1920, 1080), MediaLayout.canvas(listOf(clip(1920, 1080)), CanvasBasis.PHOTO))
        assertEquals(VideoSize(4000, 3000), MediaLayout.canvas(listOf(clip(4000, 3000, true)), CanvasBasis.VIDEO))
    }

    @Test fun percentageAndResolutionCapDoNotCompoundOrUpscale() {
        val clips = listOf(clip(3840, 2160))
        assertEquals(VideoSize(1280, 720), MediaLayout.canvas(clips, CanvasBasis.VIDEO, 50, 720))
        assertEquals(VideoSize(960, 540), MediaLayout.canvas(listOf(clip(1920, 1080)), CanvasBasis.VIDEO, 50, 720))
        assertEquals(VideoSize(852, 480), MediaLayout.canvas(listOf(clip(852, 480)), CanvasBasis.VIDEO, 100, 2160))
    }

    @Test fun invalidScaleAndResolutionAreRejected() {
        val clips = listOf(clip(852, 480))
        listOf(-1, 0, 101).forEach { scale ->
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                MediaLayout.canvas(clips, scalePercent = scale)
            }
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            MediaLayout.canvas(clips, targetShortEdge = 123)
        }
    }

    @Test fun verySmallPercentageStillProducesAnEncodableEvenCanvas() {
        assertEquals(VideoSize(2, 2), MediaLayout.canvas(listOf(clip(40, 60)), scalePercent = 1))
    }

    @Test fun equalAreaWithinThePhotoBasisUsesTheFirstPhoto() {
        val landscape = clip(4000, 3000, true)
        val portrait = clip(3000, 4000, true)
        assertEquals(VideoSize(2000, 1500), MediaLayout.canvas(listOf(clip(7680, 4320), landscape, portrait), CanvasBasis.PHOTO, 50))
        assertEquals(VideoSize(1500, 2000), MediaLayout.canvas(listOf(portrait, landscape), CanvasBasis.PHOTO, 50))
    }

    @Test fun arbitraryPercentageKeepsThePortraitAspectRatioWithinEvenPixelRounding() {
        assertEquals(VideoSize(356, 634), MediaLayout.canvas(listOf(clip(1080, 1920)), scalePercent = 33))
    }
}
