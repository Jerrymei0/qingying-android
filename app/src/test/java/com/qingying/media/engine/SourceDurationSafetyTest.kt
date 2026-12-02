package com.qingying.media.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceDurationSafetyTest {
    private fun timeline(video: Long = 30_466_667, declaredVideo: Long = 30_467_000,
        audio: Long? = 30_452_381, declaredAudio: Long? = 30_467_000) =
        MediaTimeline(video, audio, declaredVideo, declaredAudio, 914, if (audio == null) 0 else 1314)

    @Test fun actualFixtureWithCoherentTrackHeaderCanBeRecycled() {
        assertTrue(SourceDurationSafety.canRecycle(timeline()))
    }

    @Test fun shorterStaleIndexDoesNotPretendTheSourceHasAnUnreadTail() {
        assertTrue(SourceDurationSafety.canRecycle(timeline(declaredVideo = 25_533_333, declaredAudio = 25_533_333)))
    }

    @Test fun truncatedVideoMustKeepOriginalEvenIfTheDemuxerReturnsNormalEof() {
        assertFalse(SourceDurationSafety.canRecycle(timeline(video = 20_000_000)))
    }

    @Test fun truncatedAudioMustAlsoKeepOriginal() {
        assertFalse(SourceDurationSafety.canRecycle(timeline(audio = 20_000_000)))
    }

    @Test fun unknownDeclarationKeepsOriginalButARealSilentVideoIsAllowed() {
        assertFalse(SourceDurationSafety.canRecycle(timeline(declaredVideo = 0)))
        assertTrue(SourceDurationSafety.canRecycle(timeline(audio = null, declaredAudio = null)))
    }
}
