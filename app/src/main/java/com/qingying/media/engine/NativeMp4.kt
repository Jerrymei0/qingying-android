package com.qingying.media.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Container-only edits. These paths never decode or re-encode a video frame. */
object NativeMp4 {
    data class CopyResult(val approximateStartMs: Long = 0L, val durationMs: Long)

    fun trim(
        context: Context,
        source: String,
        output: File,
        startMs: Long,
        endMs: Long,
        cancel: AtomicBoolean,
        progress: (Float) -> Unit,
    ): CopyResult {
        require(startMs >= 0 && endMs > startMs) { "请填写有效的开始和结束时间。" }
        val startUs = startMs * 1000
        val endUs = endMs * 1000
        val probe = open(context, source)
        val videoIndex = findTrack(probe, "video/")
        require(videoIndex >= 0) { "该文件没有视频轨道。" }
        val actualStartUs = try {
            probe.selectTrack(videoIndex)
            probe.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            probe.sampleTime.coerceAtLeast(0)
        } finally { probe.release() }
        val extractor = open(context, source)
        val muxer = try { MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4) }
        catch (error: Exception) { extractor.release(); throw error }
        var muxerStarted = false
        try {
            val mapping = mutableMapOf<Int, Int>()
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    requireSupportedMp4(mime)
                    // Keep one primary track of each type, matching the desktop tool.
                    if (mapping.keys.any {
                            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)
                                ?.substringBefore('/') == mime.substringBefore('/')
                        }) continue
                    mapping[index] = muxer.addTrack(format)
                    extractor.selectTrack(index)
                }
            }
            setRotation(context, source, muxer)
            muxer.start()
            muxerStarted = true
            extractor.seekTo(actualStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val bufferInfo = MediaCodec.BufferInfo()
            var buffer = ByteBuffer.allocateDirect(2 * 1024 * 1024)
            var videoWritten = 0
            var lastTimeUs = 0L
            while (extractor.sampleTrackIndex >= 0) {
                checkCancelled(cancel)
                val timeUs = extractor.sampleTime
                // Allow reordered B frames near the end, but never scan the rest
                // of a long file just because one audio track ended early.
                if (timeUs > endUs + 2_000_000L) break
                val track = extractor.sampleTrackIndex
                if (timeUs >= actualStartUs && timeUs < endUs && mapping.containsKey(track)) {
                    buffer = ensureCapacity(buffer, extractor.sampleSize)
                    rejectEncrypted(extractor)
                    buffer.clear()
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) break
                    bufferInfo.set(0, size, timeUs - actualStartUs, sampleFlags(extractor))
                    muxer.writeSampleData(mapping.getValue(track), buffer, bufferInfo)
                    if (extractor.getTrackFormat(track).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                        videoWritten++
                    }
                    lastTimeUs = maxOf(lastTimeUs, timeUs - actualStartUs)
                    progress(((timeUs - actualStartUs).toDouble() / (endUs - actualStartUs)).toFloat().coerceIn(0f, 0.995f))
                }
                if (!extractor.advance()) break
            }
            check(videoWritten > 0) { "截取范围没有可复制的视频帧。" }
            checkCancelled(cancel)
            muxer.stop()
            muxerStarted = false
            return CopyResult(actualStartUs / 1000, lastTimeUs / 1000)
        } finally {
            extractor.release()
            if (muxerStarted) runCatching { muxer.stop() }
            muxer.release()
        }
    }

    fun open(context: Context, source: String): MediaExtractor = MediaExtractor().also {
        try { it.setDataSource(context, Uri.parse(source), null) }
        catch (error: Exception) { it.release(); throw error }
    }

    fun findTrack(extractor: MediaExtractor, prefix: String): Int =
        (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true
        } ?: -1

    private fun ensureCapacity(current: ByteBuffer, sampleSize: Long): ByteBuffer {
        require(sampleSize in 0..(64L * 1024 * 1024)) { "单帧过大或文件损坏，无法安全处理。" }
        return if (sampleSize <= current.capacity()) current else ByteBuffer.allocateDirect(sampleSize.toInt())
    }

    private fun requireSupportedMp4(mime: String) {
        require(supportedMp4(mime)) {
            "快速封装暂不支持 $mime。请使用精确截取模式重新编码。"
        }
    }

    private fun supportedMp4(mime: String): Boolean = mime in setOf(
        "video/avc", "video/hevc", "video/mp4v-es", "video/3gpp",
        "audio/mp4a-latm", "audio/3gpp", "audio/amr-wb")

    private fun sampleFlags(extractor: MediaExtractor): Int =
        if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0

    private fun rejectEncrypted(extractor: MediaExtractor) {
        require(extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED == 0) { "不处理加密或受 DRM 保护的媒体。" }
    }

    private fun setRotation(context: Context, source: String, muxer: MediaMuxer) {
        val metadata = MediaMetadataRetriever()
        try {
            metadata.setDataSource(context, Uri.parse(source))
            val rotation = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rotation in setOf(0, 90, 180, 270)) muxer.setOrientationHint(rotation)
        } finally { metadata.release() }
    }

    private fun checkCancelled(cancel: AtomicBoolean) {
        if (cancel.get() || Thread.currentThread().isInterrupted) throw CancellationException("任务已取消，原素材保留。")
    }
}
