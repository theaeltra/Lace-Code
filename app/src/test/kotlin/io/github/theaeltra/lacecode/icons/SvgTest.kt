package io.github.theaeltra.lacecode.icons

import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SvgTest {
    @Test
    fun stylesOverruleAttributes() {
        val svg = readSvg(
            """<?xml version="1.0"?>
            <!DOCTYPE svg PUBLIC "-//W3C//DTD SVG 1.1//EN" "http://127.0.0.1:1/svg11.dtd">
            <svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" viewBox="0 0 32 16">
                <style>/* a */ .a, .b { fill: #fff; opacity: .5 } g > .c { fill: red }</style>
                <path id="p" class="a" fill="red" d="M0 0"/>
                <path class="b" style="fill: blue !important" d="M0 0"/>
                <use xlink:href="#p"/>
                <script>alert(1)</script>
            </svg>""",
        )
        assertEquals(ViewBox(0f, 0f, 32f, 16f), svg.box)
        val (first, second, third) = svg.root.children.drop(1)
        assertEquals("#fff", first["fill"])
        assertEquals(".5", first["opacity"])
        assertEquals("blue", second["fill"])
        assertEquals(first, svg.ids[third.target])
    }

    @Test
    fun withoutAViewBoxTheSizeCounts() {
        assertEquals(ViewBox(0f, 0f, 24f, 12f), readSvg("""<svg width="24px" height="12"/>""").box)
        assertEquals(ViewBox(0f, 0f, 16f, 16f), readSvg("""<svg width="100%"/>""").box)
    }

    @Test
    fun brokenAndHostilePicturesAreRefused() {
        for (text in listOf("", "<svg>", "<html/>", "<!DOCTYPE svg [<!ENTITY a \"b\">]><svg>&a;</svg>")) {
            assertThrows(text, IOException::class.java) { readSvg(text) }
        }
        assertThrows(IOException::class.java) { readSvg("<svg>" + "<g>".repeat(100) + "</g>".repeat(100) + "</svg>") }
    }

    @Test
    fun transformsAreCombined() {
        assertArrayEquals(floatArrayOf(2f, 0f, 0f, 2f, 2f, 3f), matrixOf("translate(2 3) scale(2)"), 0.001f)
        assertArrayEquals(floatArrayOf(0f, 1f, -1f, 0f, 2f, 0f), matrixOf("rotate(90, 1, 1)"), 0.001f)
        assertArrayEquals(floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f), matrixOf("wrong(3)"), 0.001f)
    }

    @Test
    fun colorsAreReadInAllForms() {
        assertEquals(0xFFFF0000.toInt(), svgColor("#f00"))
        assertEquals(0x8800FF00.toInt(), svgColor("#0f08"))
        assertEquals(0xFF000080.toInt(), svgColor(" Navy "))
        assertEquals(0xFFFF00FF.toInt(), svgColor("rgb(255, 0, 100%)"))
        assertEquals(0x80000000.toInt(), svgColor("rgba(0,0,0,.5)"))
        assertNull(svgColor("url(#a)"))
        assertNull(svgColor("#12"))
    }
}
