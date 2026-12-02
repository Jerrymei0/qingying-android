package com.qingying.media.engine

/** An unexplained declared tail must never authorize recycling the original file. */
internal object SourceDurationSafety {
    fun canRecycle(timeline: MediaTimeline): Boolean {
        fun coherent(declared: Long, measured: Long): Boolean {
            val tolerance = maxOf(500_000L, measured / 100)
            return declared > 0 && measured > 0 && declared - measured <= tolerance
        }
        return coherent(timeline.declaredVideoUs, timeline.videoUs) &&
            (timeline.audioUs == null || coherent(timeline.declaredAudioUs ?: 0, timeline.audioUs))
    }
}
