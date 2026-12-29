package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.editor.EditedText
import io.github.theaeltra.lacecode.editor.SuggestionHost
import io.github.theaeltra.lacecode.editor.TypedText
import io.github.theaeltra.lacecode.extension.Snippet
import io.github.theaeltra.lacecode.extension.builtInSnippets
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.language.Point
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A text of one line with the cursor at its end. */
private class Line(private val inner: FakeText = FakeText(ByteArray(0))) : TypedText, EditedText by inner {
    val text get() = inner.text
    override var isInQuotes = false
    override val hasSelection get() = anchor != head
    override val cursorCount get() = 1
    override val caretRow get() = 0
    override val caretColumn get() = head

    override fun textBefore(length: Int) = text.take(head).takeLast(length)
    override fun pointOf(position: Int) = Point(0, position)
    override fun atPoint(point: Point) = point.character

    fun type(added: String) {
        inner.type(added)
        select(text.length, text.length)
    }

    override fun complete(
        start: Int,
        end: Int,
        text: String,
        isSnippet: Boolean,
        edits: JSONArray?,
        variables: JSONObject,
    ) {
        val content = this.text.replaceRange(start, end, text)
        inner.reload(content.toByteArray(), saved = false)
        select(content.length, content.length)
    }
}

class SuggestionsTest {
    private val line = Line()
    private var language = "javascript"
    private lateinit var suggestions: Suggestions

    private val host = object : SuggestionHost {
        override val typedText get() = line
        override val rowHeight get() = 20
        override val shownHeight get() = 400
        override fun xOf(column: Int) = column * 10f
        override fun topOf(row: Int) = row * 20f
        override fun edit(follow: Boolean, action: () -> Unit) {
            action()
            suggestions.onChanged()
        }
    }

    private val labels get() = suggestions.shown.map { it.label }

    private fun snippets(): List<Snippet> = builtInSnippets(language) { File("src/main/assets/$it").readText() }

    /** There is no language server at all, as in a folder that is not trusted. */
    private fun run(test: suspend () -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val file = OpenFile("1", HostPath("/p/a"), preview = false).apply { content = Content.Ready(line) }
        suggestions = Suggestions(
            scope = scope,
            view = { host },
            file = { file },
            servers = { null },
            language = { language },
            snippets = ::snippets,
            isAutomatic = { true },
            variables = { _, _ -> JSONObject() },
        )
        suggestions.onChanged()
        try {
            test()
        } finally {
            scope.cancel()
        }
    }

    private fun type(text: String) {
        for (letter in text) {
            line.type(letter.toString())
            suggestions.onChanged()
        }
    }

    @Test
    fun typingShowsSnippetsAndKeywordsWithoutAServer() = run {
        type("fo")
        until { "for" in labels }
        assertTrue("foreach" in labels)
        type("re")
        assertEquals("foreach", labels.first())
        suggestions.accept(suggestions.shown.first())
        assertTrue(line.text.startsWith("for"))
        assertTrue(line.text.length > "foreach".length)
        assertEquals(emptyList<String>(), labels)
    }

    @Test
    fun everyLanguageOffersSomething() = run {
        val starts = mapOf(
            "python" to "de", "kotlin" to "fu", "rust" to "fn", "java" to "cl", "c" to "wh", "cpp" to "cl", "csharp" to "cw",
            "go" to "fu", "php" to "fo", "shellscript" to "if", "typescriptreact" to "raf", "html" to "di", "css" to "dis",
            "json" to "tr", "yaml" to "fa", "ruby" to "de", "dart" to "st", "lua" to "lo", "sql" to "sel", "swift" to "gu",
        )
        for ((id, start) in starts) {
            language = id
            type(" $start")
            until { labels.isNotEmpty() }
        }
    }

    @Test
    fun wordsOfTheTextComeToo() = run {
        type("customer = 1; cust")
        until { "customer" in labels }
        suggestions.accept(suggestions.shown.first { it.label == "customer" })
        assertEquals("customer = 1; customer", line.text)
    }

    @Test
    fun aNameWithDashesIsReplacedWhole() = run {
        language = "css"
        type("background-co")
        until { "background-color" in labels }
        suggestions.accept(suggestions.shown.first { it.label == "background-color" })
        assertTrue(line.text, line.text.startsWith("background-color: "))
    }

    @Test
    fun textsStayQuietUnlessAsked() = run {
        line.isInQuotes = true
        type("fo")
        delay(400)
        assertEquals(emptyList<String>(), labels)
        suggestions.trigger()
        until { "for" in labels }
        suggestions.hide()
        line.isInQuotes = false
        language = "markdown"
        type(" link")
        delay(400)
        assertEquals(emptyList<String>(), labels)
    }

    @Test
    fun theListClosesWhenTheCursorMoves() = run {
        type("fo")
        until { labels.isNotEmpty() }
        line.select(0, 0)
        suggestions.onChanged()
        assertEquals(emptyList<String>(), labels)
    }
}
