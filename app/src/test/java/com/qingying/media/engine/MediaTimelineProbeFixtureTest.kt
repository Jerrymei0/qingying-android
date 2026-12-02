@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.qingying.media.engine

import android.net.Uri
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.os.ParcelFileDescriptor
import androidx.media3.common.DataReader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.inspector.MediaExtractorCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger

/** Exercises the actual demuxer and original MP4s without requiring a hardware codec. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class MediaTimelineProbeFixtureTest {
    @Test fun malformedIndexDoesNotHideTheLastFiveSeconds() {
        assertFixture("fragmented-index.mp4", 914, 30_466_667)
    }

    @Test fun landscapeAv1FragmentedMp4ReachesItsRealEnd() {
        assertFixture("landscape-av1.mp4", 915, 30_500_000)
    }

    @Test fun portraitAv1FragmentedMp4ReachesItsRealEnd() {
        assertFixture("portrait-av1.mp4", 885, 29_500_000)
    }

    @Test fun galleryContentUrisReadEveryFrameAndCloseTheirDataSources() {
        listOf(
            Triple("fragmented-index.mp4", 914L, 30_466_667L),
            Triple("landscape-av1.mp4", 915L, 30_500_000L),
            Triple("portrait-av1.mp4", 885L, 29_500_000L),
        ).forEach { (name, frames, videoUs) ->
            val uri = contentFixture(fixture(name), AtomicBoolean())
            val transferStarts = AtomicInteger()
            val transferEnds = AtomicInteger()
            val listener = object : TransferListener {
                override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
                override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) { transferStarts.incrementAndGet() }
                override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) = Unit
                override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) { transferEnds.incrementAndGet() }
            }
            val factory = DefaultDataSource.Factory(RuntimeEnvironment.getApplication()).setTransferListener(listener)
            val result = MediaTimelineProbe.read(uri, factory) {}
            val allTransfersEnded = transferStarts.get() > 0 && transferStarts.get() == transferEnds.get()
            println("DIRECT_CONTENT_PROBE file=$name result=$result allTransfersEndedAfterReturn=$allTransfersEnded transferStarts=${transferStarts.get()} transferEnds=${transferEnds.get()}")
            assertEquals(frames, result.videoSamples)
            assertTrue(kotlin.math.abs(result.videoUs - videoUs) < 40_000)
            assertTrue("Every opened ContentDataSource must end its transfer after reading", allTransfersEnded)
        }
    }

    @Test fun legacyContextUriBaselineRecordsActualSamplingOutcome() {
        val closed = AtomicBoolean()
        val uri = contentFixture(fixture("fragmented-index.mp4"), closed)
        val app = RuntimeEnvironment.getApplication()
        val readError = AtomicReference<Throwable?>()
        val reachedEnd = AtomicBoolean()
        val extractor = MediaExtractorCompat(observingFactory(readError, reachedEnd), DefaultDataSource.Factory(app))
        var count = 0
        try {
            // This is the exact entry point used by the 0.1.2 gallery preflight.
            extractor.setDataSource(app, uri, null)
            // Robolectric's provider transport may parcel/copy the AFD object;
            // observing this provider object's override is not a close contract.
            val providerObjectClosedAfterPrepare = closed.get()
            for (index in 0 until extractor.trackCount) extractor.selectTrack(index)
            while (extractor.sampleTrackIndex >= 0) {
                count++
                if (!extractor.advance()) break
            }
            println("LEGACY_CONTENT_COMPAT samplesBeforeStop=$count providerObjectClosedAfterPrepare=$providerObjectClosedAfterPrepare reachedEnd=${reachedEnd.get()} readError=${readError.get()}")
            readError.get()?.printStackTrace(System.out)
        } finally {
            extractor.release()
        }
    }

    @Test fun ioFailureDuringSampleReadingIsNotAcceptedAsACompletedVideo() {
        val original = fixture("fragmented-index.mp4")
        val bytes = original.readBytes()
        val failAt = bytes.size / 2
        var closeCount = 0
        val extractors = DefaultExtractorsFactory().createExtractors().toList()
        try {
            MediaTimelineProbe.read(open = { position ->
                var next = position.toInt()
                ProbeInputSource(DataReader { target, offset, length ->
                    if (next >= failAt) throw IOException("fixture injected I/O failure")
                    val count = minOf(length, bytes.size - next, failAt - next)
                    if (count <= 0) -1 else {
                        bytes.copyInto(target, offset, next, next + count)
                        next += count
                        count
                    }
                }, bytes.size.toLong()) { closeCount++ }
            }, extractors = extractors, checkCancelled = {})
            fail("A partial timestamp scan must never authorize a successful export")
        } catch (expected: IOException) {
            assertTrue(expected.message.orEmpty().contains("fixture injected"))
        }
        assertTrue("The reader must be closed on failure", closeCount > 0)
    }

    /** Diagnostic baseline: preserves the old compatibility path so its actual cause is visible. */
    @Test fun legacyCompatBaselineRecordsTheOriginalFileOutcome() {
        val original = fixture("fragmented-index.mp4")
        val readError = AtomicReference<Throwable?>()
        val reachedEnd = AtomicBoolean()
        val factory = observingFactory(readError, reachedEnd)
        val app = RuntimeEnvironment.getApplication()
        val extractor = MediaExtractorCompat(factory, DefaultDataSource.Factory(app))
        var count = 0
        try {
            extractor.setDataSource(Uri.fromFile(original), 0)
            for (index in 0 until extractor.trackCount) extractor.selectTrack(index)
            while (extractor.sampleTrackIndex >= 0) {
                count++
                if (!extractor.advance()) break
            }
            println("LEGACY_COMPAT file=${original.name} samples=$count reachedEnd=${reachedEnd.get()} readError=${readError.get()}")
            readError.get()?.printStackTrace(System.out)
        } finally {
            extractor.release()
        }
        // This is an observational experiment, not a proxy for the new-path assertions above.
        assertTrue("The original fixture must be exercised", original.length() > 1_000_000)
    }

    private fun assertFixture(name: String, expectedFrames: Long, expectedVideoUs: Long) {
        val original = fixture(name)
        val result = MediaTimelineProbe.read(RuntimeEnvironment.getApplication(), Uri.fromFile(original)) {}
        println("DIRECT_PROBE file=${original.name} result=$result")
        assertEquals(expectedFrames, result.videoSamples)
        assertTrue("$name video end ${result.videoUs}", kotlin.math.abs(result.videoUs - expectedVideoUs) < 40_000)
        assertTrue("$name needs its original sound", (result.audioSamples) > 1000)
        assertTrue("$name audio end ${result.audioUs}", kotlin.math.abs(requireNotNull(result.audioUs) - expectedVideoUs) < 120_000)
    }

    private fun fixture(name: String): File {
        val directory = System.getProperty("qingying.fixtureDir").orEmpty()
        val file = File(directory, name)
        assumeTrue("External personal fixtures are not bundled with source or APK", directory.isNotBlank() && file.isFile)
        return file
    }

    private fun observingFactory(readError: AtomicReference<Throwable?>, reachedEnd: AtomicBoolean): ExtractorsFactory =
        object : ExtractorsFactory {
            override fun createExtractors(): Array<Extractor> = wrap(DefaultExtractorsFactory().createExtractors())
            override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
                wrap(DefaultExtractorsFactory().createExtractors(uri, responseHeaders))

            private fun wrap(candidates: Array<Extractor>): Array<Extractor> = candidates.map { originalExtractor ->
                object : Extractor by originalExtractor {
                    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = try {
                        originalExtractor.read(input, seekPosition).also {
                            if (it == Extractor.RESULT_END_OF_INPUT) reachedEnd.set(true)
                        }
                    } catch (error: Exception) {
                        readError.set(error)
                        throw error
                    }

                    override fun getUnderlyingImplementation(): Extractor = originalExtractor.underlyingImplementation
                }
            }.toTypedArray()
        }

    private fun contentFixture(original: File, closed: AtomicBoolean): Uri {
        val app = RuntimeEnvironment.getApplication()
        val fixtureAuthority = "com.qingying.media.fixture"
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "video/mp4"
            override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor =
                object : AssetFileDescriptor(ParcelFileDescriptor.open(original, ParcelFileDescriptor.MODE_READ_ONLY),
                    0, original.length()) {
                    override fun close() {
                        closed.set(true)
                        super.close()
                    }
                }
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        }
        provider.attachInfo(app, ProviderInfo().apply { authority = fixtureAuthority })
        ShadowContentResolver.registerProviderInternal(fixtureAuthority, provider)
        // MediaStore uses a numeric ID, so also exercise format sniffing without a file extension.
        return Uri.parse("content://$fixtureAuthority/video/media/42")
    }
}
