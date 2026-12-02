@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.qingying.media.engine

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackAwareSeekMap
import androidx.media3.extractor.TrackOutput
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

/** Tests the source-duration override without an Android Uri, codec or filesystem. */
class DurationCorrectingExtractorTest {
    @Test fun ordinarySeekMapChangesDurationOnlyIncludingLaterIndexUpdates() {
        val source = FakeExtractor()
        val output = RecordingOutput()
        val wrapper = DurationCorrectingExtractor(source, 30_500_272)
        wrapper.init(output)
        val original = FixedSeekMap(25_533_333, seekable = false)
        source.output.seekMap(original)

        val corrected = output.maps.single()
        assertEquals(30_500_272L, corrected.durationUs)
        assertFalse(corrected.isSeekable)
        assertSame(original.points, corrected.getSeekPoints(20_000_000))
        assertEquals(20_000_000L, original.lastSeekTimeUs)

        // A later sidx notification must not restore the stale declared duration.
        source.output.seekMap(FixedSeekMap(25_533_333, seekable = true))
        assertEquals(2, output.maps.size)
        assertEquals(30_500_272L, output.maps.last().durationUs)
        assertTrue(output.maps.last().isSeekable)
        assertEquals(25_533_333L, original.durationUs)
    }

    @Test fun trackAwareMapKeepsTrackSpecificSeekBehavior() {
        val source = FakeExtractor()
        val output = RecordingOutput()
        DurationCorrectingExtractor(source, 30_500_272).init(output)
        val original = TrackSeekMap()
        source.output.seekMap(original)

        val corrected = output.maps.single()
        assertTrue(corrected is TrackAwareSeekMap)
        corrected as TrackAwareSeekMap
        assertEquals(30_500_272L, corrected.durationUs)
        assertTrue(corrected.isSeekable(7))
        assertFalse(corrected.isSeekable(9))
        assertSame(original.points, corrected.getSeekPoints(1_250_000, 7))
        assertEquals(7, original.lastTrackId)
        assertEquals(1_250_000L, original.lastSeekTimeUs)
        assertSame(original.points, corrected.getSeekPoints(2_000_000))
    }

    @Test fun trackCallbacksAndSampleBytesArePassedThroughUnchanged() {
        val source = FakeExtractor()
        val output = RecordingOutput()
        DurationCorrectingExtractor(source, 30_500_272).init(output)

        val track = source.output.track(7, C.TRACK_TYPE_VIDEO)
        assertSame(output.recordingTrack, track)
        track.durationUs(25_533_333)
        val sample = byteArrayOf(2, 5, 7)
        track.sampleData(ParsableByteArray(sample), sample.size)
        track.sampleMetadata(30_466_667, C.BUFFER_FLAG_KEY_FRAME, sample.size, 0, null)
        source.output.endTracks()

        assertEquals(listOf(7 to C.TRACK_TYPE_VIDEO), output.trackRequests)
        assertEquals(1, output.endCount)
        assertEquals(25_533_333L, output.recordingTrack.declaredDurationUs)
        assertArrayEquals(sample, output.recordingTrack.bytes)
        assertEquals(listOf(30_466_667L), output.recordingTrack.timestamps)
        assertEquals(listOf(C.BUFFER_FLAG_KEY_FRAME), output.recordingTrack.flags)
        assertEquals(listOf(sample.size), output.recordingTrack.sizes)
    }

    @Test fun sniffReadSeekReleaseAndUnderlyingImplementationAreDelegated() {
        val source = FakeExtractor()
        val wrapper = DurationCorrectingExtractor(source, 30_500_272)
        // Only passed through, never read by this fixture; no platform stubs are used.
        val input = Proxy.newProxyInstance(
            ExtractorInput::class.java.classLoader, arrayOf(ExtractorInput::class.java),
        ) { _, method, _ -> error("Unexpected input call: ${method.name}") } as ExtractorInput
        assertTrue(wrapper.sniff(input))
        assertSame(input, source.lastInput)
        val position = PositionHolder()
        assertEquals(Extractor.RESULT_SEEK, wrapper.read(input, position))
        assertSame(input, source.lastInput)
        assertEquals(1234L, position.position)
        wrapper.seek(4096, 8_000_000)
        assertEquals(4096L to 8_000_000L, source.lastSeek)
        assertSame(source, wrapper.underlyingImplementation)
        wrapper.release()
        assertTrue(source.released)
    }

    @Test fun nonPositiveCorrectionIsRejectedBeforeExtractorInitialization() {
        for (duration in listOf(0L, -1L, C.TIME_UNSET)) {
            val source = FakeExtractor()
            assertThrows(IllegalArgumentException::class.java) {
                DurationCorrectingExtractor(source, duration)
            }
            assertFalse(source.initialized)
        }
    }

    private class FakeExtractor : Extractor {
        lateinit var output: ExtractorOutput
        var initialized = false
        var lastInput: ExtractorInput? = null
        var lastSeek: Pair<Long, Long>? = null
        var released = false
        override fun init(output: ExtractorOutput) { this.output = output; initialized = true }
        override fun sniff(input: ExtractorInput): Boolean { lastInput = input; return true }
        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
            lastInput = input
            seekPosition.position = 1234
            return Extractor.RESULT_SEEK
        }
        override fun seek(position: Long, timeUs: Long) { lastSeek = position to timeUs }
        override fun release() { released = true }
    }

    private open class FixedSeekMap(private val duration: Long, private val seekable: Boolean = true) : SeekMap {
        val points = SeekMap.SeekPoints(SeekPoint(900_000, 4096), SeekPoint(1_100_000, 8192))
        var lastSeekTimeUs: Long? = null
        override fun getDurationUs(): Long = duration
        override fun isSeekable(): Boolean = seekable
        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints { lastSeekTimeUs = timeUs; return points }
    }

    private class TrackSeekMap : FixedSeekMap(25_533_333), TrackAwareSeekMap {
        var lastTrackId: Int? = null
        override fun isSeekable(trackId: Int): Boolean = trackId == 7
        override fun getSeekPoints(timeUs: Long, trackId: Int): SeekMap.SeekPoints {
            lastTrackId = trackId
            return getSeekPoints(timeUs)
        }
    }

    private class RecordingOutput : ExtractorOutput {
        val maps = mutableListOf<SeekMap>()
        val trackRequests = mutableListOf<Pair<Int, Int>>()
        val recordingTrack = RecordingTrack()
        var endCount = 0
        override fun seekMap(seekMap: SeekMap) { maps += seekMap }
        override fun track(id: Int, type: Int): TrackOutput { trackRequests += id to type; return recordingTrack }
        override fun endTracks() { endCount++ }
    }

    private class RecordingTrack : TrackOutput {
        var declaredDurationUs: Long? = null
        var bytes = byteArrayOf()
        val timestamps = mutableListOf<Long>()
        val flags = mutableListOf<Int>()
        val sizes = mutableListOf<Int>()
        override fun durationUs(durationUs: Long) { declaredDurationUs = durationUs }
        override fun format(format: Format) = Unit
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val buffer = ByteArray(length)
            val count = input.read(buffer, 0, length)
            if (count > 0) bytes += buffer.copyOf(count)
            return count
        }
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            val start = data.position
            bytes += data.data.copyOfRange(start, start + length)
            data.setPosition(start + length)
        }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            timestamps += timeUs
            this.flags += flags
            sizes += size
        }
    }
}
