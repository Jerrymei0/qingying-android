@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class, androidx.media3.common.util.ExperimentalApi::class)
@file:Suppress("DEPRECATION")

package com.qingying.media.engine

import android.net.Uri
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackAwareSeekMap
import androidx.media3.extractor.amr.AmrExtractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.AdtsExtractor

/**
 * Makes the playback timeline use the independently inspected source duration.
 *
 * Some fragmented MP4 files contain a stale sidx/tkhd duration, although their
 * fragment samples continue beyond it. Transformer uses the seek-map duration
 * to place the next item. Correcting only the final validation would leave that
 * placement wrong. This wrapper changes the duration alone: decoding, samples,
 * timestamps, seek points and track selection remain the Media3 defaults.
 *
 * Values are microseconds, keyed by the exact URI passed to the MediaItem.
 */
internal class DurationCorrectingExtractorsFactory(
    durationByUri: Map<String, Long>,
    private val delegate: ExtractorsFactory = DefaultExtractorsFactory()
        .setAdtsExtractorFlags(AdtsExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)
        .setAmrExtractorFlags(AmrExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING),
) : ExtractorsFactory {
    private val durations = durationByUri.toMap().also { values ->
        require(values.all { (uri, duration) -> uri.isNotBlank() && duration > 0 }) {
            "无法使用无效的源素材时长，请重新导入素材。"
        }
    }

    override fun createExtractors(): Array<Extractor> {
        check(durations.isEmpty()) { "读取素材时缺少文件地址，无法应用已校验的源素材时长。" }
        return delegate.createExtractors()
    }

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> {
        val extractors = delegate.createExtractors(uri, responseHeaders)
        val durationUs = durations[uri.toString()] ?: return extractors
        check(extractors.isNotEmpty()) { "没有可用于读取此素材的媒体解析器。" }
        return extractors.map { DurationCorrectingExtractor(it, durationUs) }.toTypedArray()
    }

    // Preserve this wrapper if callers configure the factory through a fluent API.
    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory {
        delegate.setSubtitleParserFactory(subtitleParserFactory)
        return this
    }

    override fun experimentalSetTextTrackTranscodingEnabled(enabled: Boolean): ExtractorsFactory {
        delegate.experimentalSetTextTrackTranscodingEnabled(enabled)
        return this
    }

    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecs: Int): ExtractorsFactory {
        delegate.experimentalSetCodecsToParseWithinGopSampleDependencies(codecs)
        return this
    }

    override fun setParseHagcMetadata(enabled: Boolean): ExtractorsFactory {
        delegate.setParseHagcMetadata(enabled)
        return this
    }
}

/** Separate from URI lookup so the duration/seek forwarding contract can be tested. */
internal class DurationCorrectingExtractor(
    private val delegate: Extractor,
    private val durationUs: Long,
) : Extractor by delegate {
    init {
        require(durationUs > 0) { "源素材时长必须大于零。" }
    }

    override fun init(output: ExtractorOutput) {
        delegate.init(object : ExtractorOutput by output {
            override fun seekMap(seekMap: SeekMap) {
                val corrected = if (seekMap is TrackAwareSeekMap) {
                    object : TrackAwareSeekMap by seekMap {
                        override fun getDurationUs(): Long = this@DurationCorrectingExtractor.durationUs
                    }
                } else {
                    object : SeekMap by seekMap {
                        override fun getDurationUs(): Long = this@DurationCorrectingExtractor.durationUs
                    }
                }
                output.seekMap(corrected)
            }
        })
    }

    override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation
}
