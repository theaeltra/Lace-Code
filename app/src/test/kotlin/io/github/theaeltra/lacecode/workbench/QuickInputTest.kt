package io.github.theaeltra.lacecode.workbench

import androidx.compose.ui.text.input.TextFieldValue
import io.github.theaeltra.lacecode.editor.CodeSymbol
import io.github.theaeltra.lacecode.editor.Outline
import io.github.theaeltra.lacecode.editor.SymbolKind
import io.github.theaeltra.lacecode.host.FoundFile
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostSearch
import io.github.theaeltra.lacecode.host.foundFiles
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickInputTest {
    private val root = HostPath("/p")

    private class FakeSearch : HostSearch {
        val asked = mutableListOf<String>()
        val answers = mutableMapOf<String, CompletableDeferred<List<FoundFile>>>()

        fun answer(query: String) = answers.getOrPut(query) { CompletableDeferred() }

        override suspend fun files(folder: HostPath, query: String, limit: Int, refresh: Boolean): List<FoundFile> {
            asked += if (refresh) "refresh" else query
            return answer(query).await()
        }
    }

    private val search = FakeSearch()

    private fun quick(vararg recent: String, start: String = "") = QuickInput(
        CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        search,
        root,
        recent.map { root.child(it) },
        start,
    )

    private fun files(vararg names: String) = names.map { FoundFile(root.child(it)) }

    private fun QuickInput.names() = files.map { it.path.relativeTo(this@QuickInputTest.root) }

    @Test
    fun readsWhatWasAskedFor() {
        assertEquals(QuickQuery.Commands(listOf("fold", "all")), parseQuick("> fold  all"))
        assertEquals(QuickQuery.Symbols(""), parseQuick("@"))
        assertEquals(QuickQuery.Symbols("ma:1"), parseQuick("@ma:1"))
        assertEquals(QuickQuery.Line(0, 0), parseQuick(":"))
        assertEquals(QuickQuery.Line(12, 0), parseQuick(":12"))
        assertEquals(QuickQuery.Line(12, 3), parseQuick(":12:3"))
        assertEquals(QuickQuery.Files("", 0, 0), parseQuick(""))
        assertEquals(QuickQuery.Files("src main", 0, 0), parseQuick(" src main "))
        assertEquals(QuickQuery.Files("a.rs", 12, 3), parseQuick("a.rs:12:3"))
        assertEquals(QuickQuery.Files("a.rs", 0, 0), parseQuick("a.rs:"))
        assertEquals(QuickQuery.Files("a:b", 0, 0), parseQuick("a:b"))
    }

    @Test
    fun showsRecentFilesAtOnceAndTheRestLater() {
        val quick = quick("b", "x/y")
        assertEquals(listOf("b", "x/y"), quick.names())
        assertTrue(quick.isLoading)
        search.answer("").complete(files("a", "b"))
        assertEquals(listOf("b", "x/y", "a"), quick.names())
        assertEquals(listOf("refresh"), search.asked)
    }

    @Test
    fun onlyTheLatestTextCounts() {
        val quick = quick()
        quick.onTyped(TextFieldValue("m"))
        // The names are still being read.
        assertEquals(listOf("refresh"), search.asked)
        search.answer("").complete(files("a"))
        quick.selected = 3
        quick.onTyped(TextFieldValue("ma"))
        assertEquals(0, quick.selected)
        search.answer("ma").complete(files("main"))
        search.answer("m").complete(files("m"))
        assertEquals(listOf("main"), quick.names())
        assertEquals(listOf("refresh", "m", "ma"), search.asked)
    }

    @Test
    fun tellsWhyThereAreNoFiles() {
        val quick = quick("b")
        search.answer("").completeExceptionally(HostException("disconnected", "gone"))
        assertNotNull(quick.problem)
        assertEquals(listOf("b"), quick.names())
    }

    @Test
    fun commandsDoNotAskTheHost() {
        val quick = quick(start = ">")
        search.answer("").complete(files("a"))
        quick.onTyped(TextFieldValue(">fo"))
        assertEquals(listOf("refresh"), search.asked)
        assertNull(quick.problem)
    }

    @Test
    fun symbolsStartAtTheCursor() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val symbols = List(3) { CodeSymbol("s$it", SymbolKind.Function, 0, it + 1, 1) }
        var asked = 0
        val quick = QuickInput(scope, search, root, emptyList(), "") {
            asked++
            Outline(symbols, 2)
        }
        assertNull(quick.symbols)
        quick.onTyped(TextFieldValue("@"))
        assertEquals(symbols, quick.symbols)
        assertEquals(2, quick.selected)
        quick.onTyped(TextFieldValue("@s"))
        assertEquals(0, quick.selected)
        assertEquals(1, asked)
    }

    @Test
    fun readsTheAnswerOfTheHost() {
        val answer = JSONObject("""{"files":[{"path":"src/a","matches":[0,4]},{"path":{"raw":"61ff"}}],"total":2}""")
        assertEquals(
            listOf(
                FoundFile(HostPath("/p/src/a"), listOf(0, 4)),
                FoundFile(HostPath("/p/a\uDCFF")),
            ),
            foundFiles(root, answer),
        )
    }
}
