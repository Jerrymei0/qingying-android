package com.qingying.media.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportEncodingPolicyTest {
    @Test fun lowResolutionFixtureUsesAboutEightHundredKbps() {
        val bitrate = ExportEncodingPolicy.videoBitrate(VideoSize(854, 480))
        assertEquals(799_344, bitrate)
        assertTrue(bitrate in 700_000..900_000)
        assertTrue(ExportEncodingPolicy.videoBitrate(VideoSize(852, 480)) in 700_000..900_000)
    }

    @Test fun portraitAndLandscapeWithTheSamePixelsHaveTheSameBitrate() {
        assertEquals(ExportEncodingPolicy.videoBitrate(VideoSize(854, 480)),
            ExportEncodingPolicy.videoBitrate(VideoSize(480, 854)))
    }

    @Test fun smallerCanvasNeverReceivesAHigherTarget() {
        val sizes = listOf(VideoSize(320, 180), VideoSize(640, 360), VideoSize(854, 480),
            VideoSize(1280, 720), VideoSize(1920, 1080), VideoSize(3840, 2160))
        val targets = sizes.map(ExportEncodingPolicy::videoBitrate)
        assertTrue(targets.zipWithNext().all { (smaller, larger) -> smaller <= larger })
    }

    @Test fun tinyInputsHaveAMinimumBitBudget() {
        assertEquals(256_000, ExportEncodingPolicy.videoBitrate(VideoSize(2, 2)))
        assertEquals(256_000, ExportEncodingPolicy.videoBitrate(VideoSize(320, 180)))
    }

    @Test fun fourKAndExtremeSizesStayWithinTheMaximum() {
        assertEquals(16_000_000, ExportEncodingPolicy.videoBitrate(VideoSize(3840, 2160)))
        assertEquals(16_000_000, ExportEncodingPolicy.videoBitrate(VideoSize(Int.MAX_VALUE, Int.MAX_VALUE)))
    }

    @Test fun aacTargetIsNinetySixKbps() {
        assertEquals(96_000, ExportEncodingPolicy.AUDIO_BITRATE)
        assertEquals(30, ExportEncodingPolicy.OUTPUT_FRAME_RATE)
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidCanvasIsRejected() {
        ExportEncodingPolicy.videoBitrate(VideoSize(0, 480))
    }
}
