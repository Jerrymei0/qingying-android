package com.qingying.media.engine

/** Measures a track's presentation end from its samples, independently of container indexes. */
class SampleTimeline(private val fallbackSampleDurationUs: Long) {
    init { require(fallbackSampleDurationUs > 0) { "采样时长必须大于零。" } }

    var sampleCount: Long = 0
        private set
    private var lastPtsUs = -1L
    private var penultimatePtsUs = -1L

    fun add(ptsUs: Long) {
        // Codec priming can have negative timestamps. It is not playable content before zero.
        if (ptsUs < 0) return
        sampleCount++
        when {
            ptsUs > lastPtsUs -> {
                penultimatePtsUs = lastPtsUs
                lastPtsUs = ptsUs
            }
            ptsUs < lastPtsUs && ptsUs > penultimatePtsUs -> penultimatePtsUs = ptsUs
        }
    }

    fun durationUs(declaredDurationUs: Long = 0): Long {
        require(sampleCount > 0) { "媒体轨道没有可读取的有效采样。" }
        val latestGapUs = if (penultimatePtsUs >= 0) lastPtsUs - penultimatePtsUs else 0
        // Out-of-order B frames and duplicate PTS must not change the final frame's span.
        // A damaged timestamp gap must not become an arbitrarily long final frame either.
        val maximumGapUs = multiplyOrMax(fallbackSampleDurationUs, 4)
        val minimumGapUs = maxOf(1L, fallbackSampleDurationUs / 4)
        val finalSampleUs = latestGapUs.takeIf { it in minimumGapUs..maximumGapUs }
            ?: fallbackSampleDurationUs
        val measuredEndUs = addDuration(lastPtsUs, finalSampleUs)

        // A coherent declaration can describe a shortened final audio packet or frame.
        // An index that ends before the final PTS, or seconds after it, cannot override samples.
        val declaredTailUs = if (declaredDurationUs > lastPtsUs) declaredDurationUs - lastPtsUs else 0
        val maximumTailUs = multiplyOrMax(maxOf(finalSampleUs, fallbackSampleDurationUs), 2)
        return if (declaredTailUs in 1..maximumTailUs) declaredDurationUs else measuredEndUs
    }

    private fun addDuration(ptsUs: Long, spanUs: Long): Long {
        require(ptsUs <= Long.MAX_VALUE - spanUs) { "媒体时间戳超出支持范围。" }
        return ptsUs + spanUs
    }

    private fun multiplyOrMax(value: Long, factor: Int): Long =
        if (value > Long.MAX_VALUE / factor) Long.MAX_VALUE else value * factor
}
