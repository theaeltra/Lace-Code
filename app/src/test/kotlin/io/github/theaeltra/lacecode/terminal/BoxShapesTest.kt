package io.github.theaeltra.lacecode.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val WIDTH = 9
private const val HEIGHT = 20

/** Fills the pixels that rectangles cover and counts the other shapes. */
private class Pixels : ShapeSink {
    val filled = Array(HEIGHT) { BooleanArray(WIDTH) }
    var others = 0

    override fun rect(left: Int, top: Int, right: Int, bottom: Int) {
        assertTrue("$left..$right", left in 0..right && right <= WIDTH)
        assertTrue("$top..$bottom", top in 0..bottom && bottom <= HEIGHT)
        for (y in top until bottom) for (x in left until right) filled[y][x] = true
    }

    override fun shade(alpha: Int) {
        assertTrue(alpha in 1..255)
        others++
    }

    override fun line(fromX: Int, fromY: Int, toX: Int, toY: Int) {
        others++
    }

    override fun corner(toRight: Boolean, toBottom: Boolean) {
        others++
    }

    override fun triangle(x0: Int, y0: Int, x1: Int, y1: Int, x2: Int, y2: Int) {
        others++
    }

    val isEmpty get() = others == 0 && filled.none { row -> row.any { it } }
}

class BoxShapesTest {
    private fun draw(character: Char) = Pixels().also { assertTrue(drawShape(character, WIDTH, HEIGHT, it)) }

    @Test
    fun everyShapeDrawsSomethingInsideItsCell() {
        for (character in '\u2500'..'\u259F') assertFalse("$character", draw(character).isEmpty)
        for (character in '\uE0B0'..'\uE0B3') assertFalse(draw(character).isEmpty)
        assertFalse(drawShape('a', WIDTH, HEIGHT, Pixels()))
    }

    @Test
    fun linesReachTheEdgesTheyPointTo() {
        val edges = mapOf(
            '─' to "left right", '│' to "top bottom", '┌' to "right bottom", '┘' to "left top",
            '├' to "right top bottom", '┴' to "left right top", '╬' to "left right top bottom", '╔' to "right bottom",
        )
        for ((character, expected) in edges) {
            val pixels = draw(character).filled
            val reached = buildList {
                if (pixels.any { it.first() }) add("left")
                if (pixels.any { it.last() }) add("right")
                if (pixels.first().any { it }) add("top")
                if (pixels.last().any { it }) add("bottom")
            }
            assertEquals("$character", expected, reached.joinToString(" "))
        }
    }

    @Test
    fun aFullBlockFillsTheCell() {
        assertTrue(draw('█').filled.all { row -> row.all { it } })
        val upper = draw('▀').filled
        val lower = draw('▄').filled
        for (y in 0 until HEIGHT) for (x in 0 until WIDTH) assertTrue(upper[y][x] != lower[y][x])
    }
}
