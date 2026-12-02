package com.qingying.media.engine

import com.qingying.media.model.MediaAsset
import com.qingying.media.model.MediaKind
import com.qingying.media.model.TimelineClip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SampleTimelineTest {
    @Test fun fragmentedFixtureSamplesOverrideStaleSidxDuration() {
        // fragmented-index.mp4: 914 frames at 30 fps, sidx advertises only 25.533333 s.
        val timeline = SampleTimeline(33_333L)
        repeat(914) { frame -> timeline.add(frame * 1_000_000L / 30) }
        assertEquals(914L, timeline.sampleCount)
        assertTrue(timeline.durationUs(25_533_333L) in 30_466_665L..30_466_668L)
    }

    @Test fun negativeAacPrerollDoesNotRemoveThePlayableStart() {
        val timeline = SampleTimeline(23_220L)
        listOf(-46_440L, -23_220L, 0L, 23_220L, 46_440L).forEach(timeline::add)
        assertEquals(3L, timeline.sampleCount)
        assertEquals(69_660L, timeline.durationUs())
    }

    @Test fun unorderedAndDuplicateTimestampsDoNotChangeTheEnd() {
        val timeline = SampleTimeline(33_333L)
        listOf(0L, 100_000L, 33_333L, 100_000L, 66_667L).forEach(timeline::add)
        assertEquals(5L, timeline.sampleCount)
        assertEquals(133_333L, timeline.durationUs())
    }

    @Test fun timelineStartsAtZeroRatherThanSubtractingTheFirstSample() {
        val timeline = SampleTimeline(33_333L)
        timeline.add(5_000_000L)
        assertEquals(5_033_333L, timeline.durationUs())
    }

    @Test fun plausibleDeclarationCanDescribeAShortenedFinalPacket() {
        val timeline = SampleTimeline(23_220L)
        timeline.add(30_416_689L)
        timeline.add(30_439_909L)
        assertEquals(30_452_381L, timeline.durationUs(30_452_381L))
        assertEquals(30_463_129L, timeline.durationUs(55_000_000L))
    }

    @Test fun implausibleFinalGapUsesTheKnownFrameDuration() {
        val timeline = SampleTimeline(33_333L)
        timeline.add(0)
        timeline.add(30_433_333L)
        assertEquals(30_466_666L, timeline.durationUs())
    }

    @Test(expected = IllegalArgumentException::class)
    fun trackWithOnlyPrerollHasNoPlayableSamples() {
        SampleTimeline(23_220L).apply { add(-23_220L) }.durationUs()
    }

    @Test(expected = IllegalArgumentException::class)
    fun emptyTrackCannotBeValidatedFromItsDeclarationAlone() {
        SampleTimeline(33_333L).durationUs(30_500_000L)
    }

    @Test fun repeatedSourceClipsAreCountedForEveryTimelineOccurrence() {
        val source = MediaAsset("content://same-file", "fragmented-index.mp4", MediaKind.VIDEO,
            width = 480, height = 854, durationMs = 30_467L)
        val photo = MediaAsset("content://photo", "photo.jpg", MediaKind.IMAGE,
            width = 480, height = 854)
        assertEquals(63_934L, MediaLayout.expectedDurationMs(listOf(
            TimelineClip(asset = source), TimelineClip(asset = photo), TimelineClip(asset = source))))
    }
}
