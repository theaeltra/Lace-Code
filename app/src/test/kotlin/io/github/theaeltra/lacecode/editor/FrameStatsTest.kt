package io.github.theaeltra.lacecode.editor

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameStatsTest {
    private val millisecond = 1_000_000L

    @Test
    fun countsPercentilesAndSlowFrames() {
        val stats = FrameStats.of((100 downTo 1).map { it * millisecond }, missed = 3)
        assertEquals(100, stats.count)
        assertEquals(50 * millisecond, stats.p50)
        assertEquals(95 * millisecond, stats.p95)
        assertEquals(100 * millisecond, stats.max)
        assertEquals(84, stats.slow)
        assertEquals(84.0, stats.slowPercent, 0.001)
        assertEquals(3, stats.missed)
    }

    @Test
    fun worksWithoutFrames() {
        val stats = FrameStats.of(emptyList())
        assertEquals(0L, stats.p95)
        assertEquals(0.0, stats.slowPercent, 0.0)
    }
}
