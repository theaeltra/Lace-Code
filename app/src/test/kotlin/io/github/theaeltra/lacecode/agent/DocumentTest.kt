package io.github.theaeltra.lacecode.agent

import io.github.theaeltra.lacecode.host.HostPath
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentTest {
    private fun links(text: RichText) = text.marks.filter { it.kind == MarkKind.Link }.map { it.url }

    private inline fun <reified T : Block> List<Block>.only() = filterIsInstance<T>()

    @Test
    fun theReadmeOfThisProjectIsRead() {
        val blocks = readDocument(File("../README.md").readText())

        val logo = blocks.only<Block.Picture>().first()
        assertEquals("docs/logo.svg", logo.source)
        assertEquals("Lace Code logo", logo.name)
        assertEquals(112, logo.width)

        assertEquals("Lace Code", blocks.only<Block.Heading>().first().text.text)
        val badges = blocks.only<Block.Paragraph>().first { "Release" in it.text.text }
        assertTrue("LICENSE" in links(badges.text))
        assertTrue(links(badges.text).none { it.orEmpty().endsWith(".svg)") })

        val features = blocks.only<Block.Grid>().first()
        assertTrue(features.header.isEmpty())
        assertEquals("Editor", features.rows.first().first().text)
        assertTrue(blocks.only<Block.Paragraph>().none { "<div" in it.text.text || "</div" in it.text.text })
    }

    @Test
    fun linesAreJoinedUnlessTheyAreBroken() {
        val blocks = readDocument("One\ntwo  \nthree\\\nfour<br>five\n\nsix")
        assertEquals("One two\nthree\nfour\nfive", (blocks[0] as Block.Paragraph).text.text)
        assertEquals("six", (blocks[1] as Block.Paragraph).text.text)
    }

    @Test
    fun underlinedLinesAreHeadings() {
        val blocks = readDocument("Title\n=====\n\nPart\n---\n\ntext\n\n---\n")
        assertEquals(1, (blocks[0] as Block.Heading).level)
        assertEquals(2, (blocks[1] as Block.Heading).level)
        assertEquals(Block.Rule, blocks[3])
    }

    @Test
    fun referencesFindTheirAddress() {
        val blocks = readDocument("See [the guide][g], [Home], and [none].\n\n[g]: docs/a.md \"A\"\n[home]: https://a.b\n")
        val text = (blocks.single() as Block.Paragraph).text
        assertEquals("See the guide, Home, and [none].", text.text)
        assertEquals(listOf("docs/a.md", "https://a.b"), links(text))
    }

    @Test
    fun commonHtmlIsUnderstoodAndOtherNamesStay() {
        val blocks = readDocument(
            "<!-- hidden\nnote -->\n<p align=\"center\">\n  <a href=\"x.md\"><b>Go</b></a> &amp; List<String>\n</p>\n" +
                "<ul><li>one</li><li>two</li></ul>",
        )
        val text = (blocks[0] as Block.Paragraph).text
        assertEquals("Go & List<String>", text.text)
        assertEquals(listOf("x.md"), links(text))
        assertEquals(listOf("one", "two"), blocks.only<Block.ListItem>().map { it.text.text })
    }

    @Test
    fun codeIsLeftAlone() {
        val code = "<b>&amp;</b>\n[a]: b\n<!-- c -->"
        val blocks = readDocument("```html\n$code\n```\n\nUse `<b>&lt;`.\n\n[a]: c")
        assertEquals(code, (blocks[0] as Block.Code).text)
        assertEquals("Use <b>&lt;.", (blocks[1] as Block.Paragraph).text.text)
    }

    @Test
    fun settingsAtTheStartAreCode() {
        val blocks = readDocument("---\ntitle: A\n---\n# B")
        assertEquals("title: A", (blocks[0] as Block.Code).text)
        assertEquals("B", (blocks[1] as Block.Heading).text.text)
    }

    @Test
    fun picturesFromTheWebAreLinks() {
        val blocks = readDocument("![a](https://a.b/c.png)\n\n![shot](img/a%20b.png)\n\ntext ![in](d.png) line")
        assertEquals(listOf("https://a.b/c.png"), links((blocks[0] as Block.Paragraph).text))
        assertEquals(Block.Picture("shot", "img/a%20b.png", null, null), blocks[1])
        assertTrue(blocks[2] is Block.Paragraph)
    }

    @Test
    fun tablesKeepTheirCells() {
        val grid = readDocument("| a | b |\n|---|---|\n| **1** | x \\| y |").single() as Block.Grid
        assertEquals(listOf("a", "b"), grid.header.map { it.text })
        assertEquals(listOf("1", "x | y"), grid.rows.single().map { it.text })
    }

    @Test
    fun pathsStartAtTheFileOrTheProject() {
        val root = HostPath("/h/p")
        fun path(text: String) = documentPath(text, HostPath("/h/p/docs"), root, HostPath("/h"))
        assertEquals("/h/p/docs/a b.md", path("a%20b.md"))
        assertEquals("/h/p/README.md", path("../README.md"))
        assertEquals("/h/p/img/a.png", path("/img/a.png?raw=true"))
        assertEquals("/h/p/docs/a+b.md", path("a+b.md"))
    }

    @Test
    fun anchorsFindTheirHeading() {
        val blocks = readDocument("# What is it?\n\ntext\n\n## Set up\n\n## Set up")
        assertEquals(0, headingAt(blocks, "what-is-it"))
        assertEquals(2, headingAt(blocks, "set-up"))
        assertEquals(3, headingAt(blocks, "set-up-1"))
        assertEquals(-1, headingAt(blocks, "gone"))
    }

    @Test
    fun wideColumnsShrinkFirst() {
        assertEquals(listOf(50f, 60f), fitColumns(listOf(50f, 60f), room = 200f, least = 40f))
        assertEquals(listOf(50f, 150f), fitColumns(listOf(50f, 400f), room = 200f, least = 40f))
        assertEquals(listOf(120f, 120f), fitColumns(listOf(300f, 400f), room = 100f, least = 120f))
    }

    @Test(timeout = 20_000)
    fun strangeTextIsReadInTime() {
        val parts = listOf(
            "[", "<a ", "![", "`", "<!--", "&", "[a][",
            "| ", "> ", "<div", "![a](b ", "![a](", "[![a](b)](", "\\",
        )
        for (part in parts) {
            readDocument(part.repeat(20_000))
        }
    }

    @Test
    fun onlyMarkdownHasAPreview() {
        assertTrue(isMarkdown("README.md") && isMarkdown("a.MARKDOWN"))
        assertTrue(!isMarkdown("md") && !isMarkdown("a.mdc") && !isMarkdown("a.rs"))
    }
}
