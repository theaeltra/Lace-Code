package io.github.theaeltra.lacecode.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTest {
    /** The marked parts as `kind:text`. */
    private fun marks(source: String) = readInline(source).let { rich ->
        rich.marks.map { "${it.kind}:${rich.text.substring(it.start, it.end)}" }
    }

    @Test
    fun blocksAreTold() {
        val blocks = readMarkdown(
            """
            # Title #

            One
            two

            - a
            - [x] b
            1. c

            > said

            ---
            ```rust
            fn a() {}

            ```
            """.trimIndent(),
        )
        assertEquals("Title", (blocks[0] as Block.Heading).text.text)
        assertEquals("One\ntwo", (blocks[1] as Block.Paragraph).text.text)
        assertEquals("•", (blocks[2] as Block.ListItem).marker)
        assertEquals("☑", (blocks[3] as Block.ListItem).marker)
        assertEquals("1.", (blocks[4] as Block.ListItem).marker)
        assertEquals("said", (blocks[5] as Block.Quote).text.text)
        assertEquals(Block.Rule, blocks[6])
        assertEquals("rust", (blocks[7] as Block.Code).language)
        assertTrue((blocks[7] as Block.Code).text.startsWith("fn a() {}"))
        assertEquals(8, blocks.size)
    }

    @Test
    fun anUnfinishedCodeBlockIsShown() {
        assertEquals("let a", (readMarkdown("```\nlet a").single() as Block.Code).text)
    }

    @Test
    fun tablesAreAligned() {
        val table = readMarkdown("| a | b |\n|---|---|\n| long | c |").single() as Block.Table
        assertEquals("a    │ b", table.text.lines()[0])
        assertEquals("long │ c", table.text.lines()[2])
    }

    @Test
    fun inlineMarksAreFound() {
        assertEquals(listOf("Bold:b", "Italic:i", "Code:c", "Strike:s"), marks("**b** *i* `c` ~~s~~"))
        assertEquals("b i c s", readInline("**b** *i* `c` ~~s~~").text)
    }

    @Test
    fun namesWithUnderscoresStay() {
        assertEquals("my_file_name", readInline("my_file_name").text)
        assertTrue(readInline("my_file_name and 2 * 3 * 4").marks.isEmpty())
    }

    @Test
    fun linksKeepTheirAddress() {
        val link = readInline("see [here](https://a.example/x) and https://b.example.")
        assertEquals(listOf("https://a.example/x", "https://b.example"), link.marks.map { it.url })
        assertEquals("see here and https://b.example.", link.text)
        assertEquals("pic", readInline("![pic](https://a.example/p.png)").text)
    }

    @Test
    fun unmatchedSignsStay() {
        for (text in listOf("a ** b", "![x", "[x] y", "`a", "a_", "<b>x</b>")) {
            assertEquals(text, readInline(text).text)
        }
        assertEquals("*a*", readInline("\\*a\\*").text)
    }

    @Test
    fun longHostileTextIsFast() {
        val start = System.nanoTime()
        for (piece in listOf("[", "*", "`", "![", "**a", "_", "<", "~~")) readMarkdown(piece.repeat(50_000))
        assertTrue((System.nanoTime() - start) / 1_000_000_000 < 10)
    }
}
