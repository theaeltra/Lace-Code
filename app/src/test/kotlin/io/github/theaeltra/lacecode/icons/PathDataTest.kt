package io.github.theaeltra.lacecode.icons

import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PathDataTest {
    private fun read(data: String): List<String> {
        val steps = ArrayList<String>()
        fun add(name: String, vararg numbers: Float) {
            steps += (listOf(name) + numbers.map { ((it * 100).roundToInt() / 100f).toString() }).joinToString(" ")
        }
        readPath(
            data,
            object : PathSink {
                override fun move(x: Float, y: Float) = add("M", x, y)

                override fun line(x: Float, y: Float) = add("L", x, y)

                override fun cubic(x1: Float, y1: Float, x2: Float, y2: Float, x: Float, y: Float) =
                    add("C", x1, y1, x2, y2, x, y)

                override fun close() = add("Z")
            },
        )
        return steps
    }

    @Test
    fun linesAreReadInBothForms() {
        val square = listOf("M 1.0 2.0", "L 3.0 2.0", "L 3.0 4.0", "L 1.0 4.0", "Z")
        assertEquals(square, read("M1 2H3V4H1Z"))
        assertEquals(square, read("m1,2h2v2h-2z"))
        assertEquals(square, read("M1 2 3 2 3 4L1 4z"))
        assertEquals(listOf("M 0.5 0.5", "L -0.5 100.0"), read("M.5.5L-.5 1e2"))
    }

    @Test
    fun curvesBecomeCubic() {
        assertEquals(listOf("M 0.0 0.0", "C 2.0 2.0 4.0 2.0 6.0 0.0"), read("M0 0Q3 3 6 0"))
        assertEquals("C 1.0 -1.0 2.0 -1.0 2.0 0.0", read("M0 0C0 1 1 1 1 0S2-1 2 0").last())
        assertEquals("C 8.0 -2.0 10.0 -2.0 12.0 0.0", read("M0 0Q3 3 6 0T12 0").last())
    }

    @Test
    fun arcsMayHaveTheirFlagsWithoutBlanks() {
        for (data in listOf("M0 0a1 1 0 011 1", "M0 0a1 1 0 0 1 1 1", "M0 0A1 1 0 01 1 1")) {
            val steps = read(data)
            assertTrue(data, steps.size >= 2 && steps.last().startsWith("C ") && steps.last().endsWith(" 1.0 1.0"))
        }
        assertEquals("a flat arc is a line", "L 4.0 0.0", read("M0 0A0 5 0 0 1 4 0").last())
    }

    @Test
    fun wrongDataEndsThePath() {
        assertEquals(listOf("M 1.0 1.0", "L 2.0 2.0"), read("M1 1L2 2Lx 5L3 3"))
        assertEquals(emptyList<String>(), read(""))
        assertEquals(emptyList<String>(), read("L1 1"))
    }
}
