package io.github.theaeltra.lacecode.extension

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltInSnippetsTest {
    private val assets = File("src/main/assets")

    private fun snippets(language: String) = builtInSnippets(language) { File(assets, it).readText() }

    @Test
    fun everyLanguageHasItsSnippets() {
        val languages = listOf(
            "javascript", "javascriptreact", "typescript", "typescriptreact", "vue", "svelte", "html", "css", "scss", "less",
            "python", "kotlin", "rust", "java", "c", "cpp", "csharp", "go", "php", "shellscript", "ruby", "swift", "dart",
            "lua", "sql", "groovy", "markdown",
        )
        for (language in languages) {
            val prefixes = snippets(language).flatMap { it.prefixes }
            assertTrue("$language has ${prefixes.size}", prefixes.size >= 9)
        }
        assertEquals(emptyList<Snippet>(), snippets("plaintext"))
    }

    @Test
    fun everyFileIsUsed() {
        val used = listOf("javascriptreact", "typescriptreact", "scss") +
            File(assets, "snippets").list().orEmpty().map { it.removeSuffix(".json") }
        val files = used.flatMap(::builtInSnippetFiles).toSet()
        assertEquals(File(assets, "snippets").list().orEmpty().map { it.removeSuffix(".json") }.toSet(), files)
    }

    @Test
    fun aTagFollowsTheBracketThatIsThere() {
        val tags = snippets("html")
        val (snippet, prefix) = snippetAtEnd("  <div", tags)!!
        assertEquals("div", prefix)
        assertTrue(snippet.body.startsWith("div>"))
        assertTrue(snippetAtEnd("  div", tags)!!.first.body.startsWith("<div>"))
    }
}
