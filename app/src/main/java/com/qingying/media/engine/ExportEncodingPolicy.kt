package com.qingying.media.engine

import kotlin.math.roundToInt

/** Balanced H.264 targets for a 30 fps export; the device encoder may adjust the request. */
object ExportEncodingPolicy {
    const val AUDIO_BITRATE = 96_000
    const val OUTPUT_FRAME_RATE = 30
    const val MIN_VIDEO_BITRATE = 256_000
    const val MAX_VIDEO_BITRATE = 16_000_000
    private const val BITS_PER_PIXEL_PER_FRAME = 0.065

    fun videoBitrate(size: VideoSize): Int {
        require(size.width > 0 && size.height > 0) { "输出视频尺寸无效。" }
        // Compute from the actual supported output size, rather than the original photo size
        // or an efficient source codec's bitrate. H.264 and AV1 need different bit budgets.
        val target = size.width.toDouble() * size.height * OUTPUT_FRAME_RATE * BITS_PER_PIXEL_PER_FRAME
        return target.coerceIn(MIN_VIDEO_BITRATE.toDouble(), MAX_VIDEO_BITRATE.toDouble()).roundToInt()
    }
}
