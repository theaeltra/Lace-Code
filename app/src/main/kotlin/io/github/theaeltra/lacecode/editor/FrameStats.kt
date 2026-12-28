package io.github.theaeltra.lacecode.editor

import kotlin.math.ceil

/** How long frames or edits took. Times are in nanoseconds. */
internal data class FrameStats(
    val count: Int,
    val p50: Long,
    val p95: Long,
    val max: Long,
    /** Frames that took longer than one frame at 60 Hz. */
    val slow: Int,
    /** Frames that Android counts as late. Null when it does not say. */
    val missed: Int?,
) {
    val slowPercent get() = if (count == 0) 0.0 else 100.0 * slow / count

    companion object {
        const val FRAME_60_HZ = 1_000_000_000L / 60

        fun of(times: List<Long>, missed: Int? = null): FrameStats {
            val sorted = times.sorted()
            fun percentile(part: Double) =
                if (sorted.isEmpty()) 0L else sorted[ceil(sorted.size * part).toInt().coerceAtLeast(1) - 1]
            return FrameStats(
                count = sorted.size,
                p50 = percentile(0.50),
                p95 = percentile(0.95),
                max = sorted.lastOrNull() ?: 0L,
                slow = sorted.count { it > FRAME_60_HZ },
                missed = missed,
            )
        }
    }
}
