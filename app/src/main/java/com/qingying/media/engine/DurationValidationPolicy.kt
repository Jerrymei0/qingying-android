package com.qingying.media.engine

import java.util.Locale
import kotlin.math.abs

/** Keeps duration checks independent of platform metadata and source cleanup decisions. */
object DurationValidationPolicy {
    data class Verdict(
        val expectedMs: Long,
        val actualVideoMs: Long,
        val actualAudioMs: Long?,
        val toleranceMs: Long,
    ) {
        val valid: Boolean get() = expectedMs > 0 &&
            actualVideoMs > 0 && abs(expectedMs - actualVideoMs) <= toleranceMs &&
            (actualAudioMs == null || (actualAudioMs > 0 && abs(expectedMs - actualAudioMs) <= toleranceMs))

        val errorMessage: String? get() {
            if (valid) return null
            return buildString {
                append("成片时长与预期不符：预计 ${seconds(expectedMs)} 秒，实际画面 ${seconds(actualVideoMs)} 秒")
                append("（差 ${seconds(difference(expectedMs, actualVideoMs))} 秒）")
                actualAudioMs?.let {
                    append("，实际声音 ${seconds(it)} 秒（差 ${seconds(difference(expectedMs, it))} 秒）")
                }
                append("，允许偏差 ${seconds(toleranceMs)} 秒。未保存成片，原素材保留。")
            }
        }

        private fun difference(expected: Long, actual: Long): Long =
            if (expected >= 0 && actual >= 0) abs(expected - actual) else Long.MAX_VALUE
    }

    fun toleranceMs(expectedMs: Long, clipCount: Int, trashSources: Boolean): Long {
        require(clipCount >= 0) { "片段数量无效。" }
        return maxOf(500L, clipCount * 60L, if (trashSources) 0 else expectedMs.coerceAtLeast(0) / 100)
    }

    /** Pass null for audio only when this operation permits an output without audio. */
    fun evaluate(
        expectedMs: Long,
        actualVideoMs: Long,
        actualAudioMs: Long?,
        clipCount: Int,
        trashSources: Boolean,
    ): Verdict = Verdict(expectedMs, actualVideoMs, actualAudioMs,
        toleranceMs(expectedMs, clipCount, trashSources))

    fun requireValid(
        expectedMs: Long,
        actualVideoMs: Long,
        actualAudioMs: Long?,
        clipCount: Int,
        trashSources: Boolean,
    ): Verdict = evaluate(expectedMs, actualVideoMs, actualAudioMs, clipCount, trashSources).also {
        require(it.valid) { requireNotNull(it.errorMessage) }
    }

    private fun seconds(milliseconds: Long): String = String.format(Locale.ROOT, "%.3f", milliseconds / 1000.0)
}
