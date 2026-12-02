package com.qingying.media.engine

import com.qingying.media.model.CanvasBasis
import com.qingying.media.model.MediaKind
import com.qingying.media.model.TimelineClip
import kotlin.math.max
import kotlin.math.roundToInt

/** Geometry uses display dimensions (including rotation) supplied by the media repository. */
data class VideoSize(val width: Int, val height: Int) {
    val pixels: Long get() = width.toLong() * height
    val shortEdge: Int get() = minOf(width, height)
}

object MediaLayout {
    fun largest(clips: List<TimelineClip>, targetShortEdge: Int = 0): VideoSize =
        canvas(clips, CanvasBasis.VIDEO, scalePercent = 100, targetShortEdge = targetShortEdge)

    /** Scale the chosen source canvas, then apply an optional additional short-edge cap. */
    fun canvas(
        clips: List<TimelineClip>,
        basis: CanvasBasis = CanvasBasis.VIDEO,
        scalePercent: Int = 100,
        targetShortEdge: Int = 0,
    ): VideoSize {
        require(clips.isNotEmpty()) { "请先加入照片或视频。" }
        require(scalePercent in 1..100) { "画布缩放比例应在 1%～100% 之间。" }
        requireShortEdge(targetShortEdge)
        val assets = clips.map { it.asset }
        val videos = assets.filter { it.kind == MediaKind.VIDEO }
        val photos = assets.filter { it.kind == MediaKind.IMAGE }
        // A selected type falls back only when it is absent. Invalid metadata
        // must still fail rather than silently changing the requested canvas.
        val candidates = when (basis) {
            CanvasBasis.VIDEO -> videos.ifEmpty { photos }
            CanvasBasis.PHOTO -> photos.ifEmpty { videos }
            CanvasBasis.ALL -> assets.filter { it.kind != MediaKind.AUDIO }
        }
        val largest = candidates.filter { it.width > 0 && it.height > 0 }
            .maxByOrNull { it.width.toLong() * it.height }
            ?: error("无法读取素材尺寸，请重新导入。")
        val size = VideoSize(largest.width, largest.height)
        // Combine the two limits before rounding, so a 50% scale plus a 720p
        // cap means "at most 720p", rather than reducing the cap to 360p.
        val scale = scalePercent / 100.0
        val cappedScale = if (targetShortEdge == 0) scale else
            minOf(scale, targetShortEdge.toDouble() / size.shortEdge)
        return VideoSize(even(size.width * cappedScale), even(size.height * cappedScale))
    }

    fun resize(size: VideoSize, targetShortEdge: Int, allowUpscale: Boolean = true): VideoSize {
        require(size.width > 0 && size.height > 0) { "视频尺寸无效。" }
        requireShortEdge(targetShortEdge)
        val scale = if (targetShortEdge == 0) 1.0 else
            targetShortEdge.toDouble() / size.shortEdge
        val ratio = if (allowUpscale) scale else minOf(1.0, scale)
        return VideoSize(even(size.width * ratio), even(size.height * ratio))
    }

    fun expectedDurationMs(clips: List<TimelineClip>): Long = clips.sumOf {
        if (it.asset.kind == MediaKind.IMAGE) {
            require(it.imageDurationMs in 100L..3_600_000L) { "照片时长应在 0.1～3600 秒之间。" }
            it.imageDurationMs
        } else {
            require(it.asset.durationMs > 0) { "无法读取视频时长：${it.asset.name}" }
            it.asset.durationMs
        }
    }

    private fun even(value: Double): Int = max(2, (value / 2).roundToInt() * 2)

    private fun requireShortEdge(targetShortEdge: Int) {
        require(targetShortEdge == 0 || targetShortEdge in setOf(480, 720, 1080, 1440, 2160)) {
            "不支持的输出分辨率。"
        }
    }
}
