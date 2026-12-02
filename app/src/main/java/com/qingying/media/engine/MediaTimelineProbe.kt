@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.qingying.media.engine

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import java.io.EOFException

/** Durations measured from encoded samples, independently of a container's seek index. */
internal data class MediaTimeline(
    val videoUs: Long,
    val audioUs: Long?,
    val declaredVideoUs: Long,
    val declaredAudioUs: Long?,
    val videoSamples: Long,
    val audioSamples: Long,
) {
    val durationUs: Long get() = maxOf(videoUs, audioUs ?: 0)
}

/** One open range of the source. length is the absolute file length, not remaining bytes. */
internal class ProbeInputSource(val reader: DataReader, val length: Long, val close: () -> Unit)

internal object MediaTimelineProbe {
    /** Reads compressed data without decoding, using the same extractors as Transformer. */
    fun read(context: Context, uri: Uri, checkCancelled: () -> Unit): MediaTimeline =
        read(uri, DefaultDataSource.Factory(context), checkCancelled)

    /** The injectable factory lets tests observe the real DataSource transfer/close lifecycle. */
    internal fun read(uri: Uri, factory: DataSource.Factory, checkCancelled: () -> Unit): MediaTimeline {
        return read(
            open = { position ->
                val source = factory.createDataSource()
                try {
                    val remaining = source.open(DataSpec.Builder().setUri(uri).setPosition(position).build())
                    ProbeInputSource(source,
                        if (remaining == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else position + remaining,
                        source::close)
                } catch (error: Throwable) {
                    runCatching { source.close() }
                    throw error
                }
            },
            extractors = DefaultExtractorsFactory().createExtractors(uri, emptyMap()).toList(),
            checkCancelled = checkCancelled,
        )
    }

    /**
     * Shared by Android content/file URIs and the real-file JVM regression tests.
     * Calling Extractor directly avoids MediaExtractorCompat converting parsing
     * errors into EOF and avoids its sample-queue/MediaFormat compatibility layer.
     */
    internal fun read(
        open: (Long) -> ProbeInputSource,
        extractors: List<Extractor>,
        checkCancelled: () -> Unit,
    ): MediaTimeline {
        var source: ProbeInputSource? = null
        val tracks = linkedMapOf<Int, ProbeTrack>()
        var indexedDurationUs = 0L
        try {
            checkCancelled()
            val initial = open(0)
            source = initial
            var input = DefaultExtractorInput(initial.reader, 0, initial.length)
            val chosen = extractors.firstOrNull { extractor ->
                checkCancelled()
                try {
                    extractor.sniff(input)
                } catch (_: EOFException) {
                    false
                } finally {
                    input.resetPeekPosition()
                }
            } ?: throw IllegalArgumentException("无法识别素材的媒体格式，原素材保留。")
            chosen.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = tracks.getOrPut(id) {
                    ProbeTrack(type, checkCancelled)
                }

                override fun endTracks() = Unit

                override fun seekMap(seekMap: SeekMap) {
                    indexedDurationUs = seekMap.durationUs.coerceAtLeast(0)
                }
            })
            val requestedPosition = PositionHolder()
            while (true) {
                checkCancelled()
                when (chosen.read(input, requestedPosition)) {
                    Extractor.RESULT_CONTINUE -> Unit
                    Extractor.RESULT_END_OF_INPUT -> break
                    Extractor.RESULT_SEEK -> {
                        val position = requestedPosition.position
                        require(position >= 0 && (input.length < 0 || position <= input.length)) {
                            "素材请求了无效的文件位置，原素材保留。"
                        }
                        source?.close?.invoke()
                        source = null
                        val reopened = open(position)
                        source = reopened
                        input = DefaultExtractorInput(reopened.reader, position, reopened.length)
                    }
                    else -> error("媒体解析器返回无效状态，原素材保留。")
                }
            }
            checkCancelled()
            val video = tracks.values.firstOrNull { it.isVideo }
                ?: throw IllegalArgumentException("素材缺少可读取的视频轨道，原素材保留。")
            val audio = tracks.values.firstOrNull { it.isAudio }
            val declaredVideoUs = video.declaredDurationUs.takeIf { it > 0 } ?: indexedDurationUs
            val declaredAudioUs = audio?.let { it.declaredDurationUs.takeIf { duration -> duration > 0 } ?: indexedDurationUs }
            return MediaTimeline(
                videoUs = video.measuredDurationUs(declaredVideoUs),
                audioUs = audio?.measuredDurationUs(declaredAudioUs ?: 0),
                declaredVideoUs = declaredVideoUs,
                declaredAudioUs = declaredAudioUs,
                videoSamples = video.sampleCount,
                audioSamples = audio?.sampleCount ?: 0,
            )
        } finally {
            runCatching { source?.close?.invoke() }
            // All candidates are created once; none survives the inspection.
            extractors.forEach { extractor -> runCatching { extractor.release() } }
        }
    }
}

/** Discards encoded bytes while retaining only presentation timestamps and track metadata. */
private class ProbeTrack(private val type: Int, private val checkCancelled: () -> Unit) : TrackOutput {
    private var format: Format? = null
    private var timeline: SampleTimeline? = null
    private val discard = ByteArray(16 * 1024)
    var declaredDurationUs = 0L
        private set
    val isVideo: Boolean get() = type == C.TRACK_TYPE_VIDEO && format?.sampleMimeType?.startsWith("video/") == true
    val isAudio: Boolean get() = type == C.TRACK_TYPE_AUDIO && format?.sampleMimeType?.startsWith("audio/") == true
    val sampleCount: Long get() = timeline?.sampleCount ?: 0

    override fun format(format: Format) {
        this.format = format
    }

    override fun durationUs(durationUs: Long) {
        if (durationUs > 0) declaredDurationUs = durationUs
    }

    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
        checkCancelled()
        if (length == 0) return 0
        val count = input.read(discard, 0, minOf(length, discard.size))
        if (count == C.RESULT_END_OF_INPUT && !allowEndOfInput) throw EOFException("素材采样数据不完整。")
        return count
    }

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        checkCancelled()
        data.position += length
    }

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        checkCancelled()
        require(cryptoData == null && flags and C.BUFFER_FLAG_ENCRYPTED == 0) {
            "不处理加密或受 DRM 保护的媒体。"
        }
        if (isVideo || isAudio) {
            val samples = timeline ?: SampleTimeline(sampleDurationUs(requireNotNull(format))).also { timeline = it }
            samples.add(timeUs)
        }
    }

    fun measuredDurationUs(declared: Long): Long = requireNotNull(timeline) { "媒体轨道没有可读取的有效采样。" }.durationUs(declared)

    private fun sampleDurationUs(format: Format): Long {
        if (isVideo) {
            val rate = format.frameRate.toDouble().takeIf { it.isFinite() && it > 0 } ?: 30.0
            return (1_000_000 / rate).toLong().coerceAtLeast(1)
        }
        val rate = format.sampleRate.takeIf { it > 0 } ?: 48_000
        return when (format.sampleMimeType) {
            "audio/mp4a-latm" -> 1024_000_000L / rate
            "audio/mpeg" -> 1152_000_000L / rate
            else -> 20_000L
        }.coerceAtLeast(1)
    }
}
