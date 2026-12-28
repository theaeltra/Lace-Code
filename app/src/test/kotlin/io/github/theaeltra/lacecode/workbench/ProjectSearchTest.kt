package io.github.theaeltra.lacecode.workbench

import androidx.compose.ui.text.input.TextFieldValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.editor.SearchQuery
import io.github.theaeltra.lacecode.editor.TextMatch
import io.github.theaeltra.lacecode.host.FileMatches
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostTextSearch
import io.github.theaeltra.lacecode.host.Lines
import io.github.theaeltra.lacecode.host.Replaced
import io.github.theaeltra.lacecode.host.SearchEnd
import io.github.theaeltra.lacecode.host.TextSearch
import io.github.theaeltra.lacecode.host.fileMatches
import io.github.theaeltra.lacecode.host.replaced
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectSearchTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val root = HostPath("/p")
    private val a = HostPath("/p/a.rs")
    private val b = HostPath("/p/b.rs")
    private val files = FakeFiles()
    private val notices = Notices()

    private class FakeSearch : HostTextSearch {
        var found = emptyList<FileMatches>()
        val asked = mutableListOf<TextSearch>()
        val gates = mutableMapOf<String, CompletableDeferred<Unit>>()
        val replacedFiles = mutableListOf<List<FileMatches>>()
        var failed = emptyMap<HostPath, String>()
        var problem: HostException? = null
        val undone = mutableListOf<String>()

        override suspend fun search(
            folder: HostPath,
            search: TextSearch,
            skip: List<HostPath>,
            onFound: (FileMatches) -> Unit,
        ): SearchEnd {
            asked += search
            problem?.let { throw it }
            found.filter { it.path !in skip }.forEach(onFound)
            gates[search.query.text]?.await()
            return SearchEnd(isTruncated = false, skipped = skip)
        }

        override suspend fun replace(
            folder: HostPath,
            query: SearchQuery,
            replacement: String,
            files: List<FileMatches>,
        ): Replaced {
            replacedFiles += files
            return Replaced("id", files.size - failed.size, 0, failed)
        }

        override suspend fun undo(folder: HostPath, id: String): Replaced {
            undone += id
            return Replaced(null, 1, 0, emptyMap())
        }
    }

    private val host = FakeSearch()

    private fun match(number: Int, line: Int = number + 1) = TextMatch(number, line, 1, "one", 0, 3, "two")

    private fun matches(path: HostPath, count: Int) =
        FileMatches(path, versionOf(path.text.toByteArray()), List(count) { match(it) })

    private fun run(test: suspend (ProjectSearch, Editors) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val storage = AppStorage(folder.root).project(root)
        val editors = Editors(scope, files, storage, notices, Dispatchers.IO) { content, _ -> FakeText(content) }
        try {
            test(ProjectSearch(scope, root, host, editors, notices), editors)
        } finally {
            scope.cancel()
        }
    }

    private suspend fun ProjectSearch.find(text: String) {
        onTyped(TextFieldValue(text))
        until { !isRunning }
    }

    @Test
    fun listsFilesInOrderAndHidesSome() = run { search, _ ->
        host.found = listOf(matches(b, 1), matches(a, 2))
        search.find("one")
        assertEquals(listOf(a, b), search.results.map { it.path })
        assertEquals(5, search.rows.size)
        assertEquals(3, search.matchCount)
        search.toggle(a)
        assertEquals(3, search.rows.size)
        search.dismiss(search.results[0], search.results[0].matches[0])
        search.dismiss(search.results[1])
        assertEquals(listOf(listOf(1)), search.results.map { file -> file.matches.map { it.number } })
        // Hidden results stay hidden for the same query only.
        search.showReplacement(true)
        until { !search.isRunning }
        assertEquals(1, search.matchCount)
        search.find("on")
        assertEquals(3, search.matchCount)
        search.find("")
        assertTrue(search.rows.isEmpty())
    }

    @Test
    fun onlyTheNewestQueryCounts() = run { search, _ ->
        host.found = listOf(matches(a, 1))
        host.gates["slow"] = CompletableDeferred()
        search.change(SearchQuery("slow"))
        until { search.results.isNotEmpty() }
        assertTrue(search.isRunning)
        search.showReplacement(true)
        assertFalse(search.canReplace)
        host.found = listOf(matches(b, 1))
        search.find("fast")
        assertEquals(listOf(b), search.results.map { it.path })
        assertTrue(search.canReplace)
    }

    @Test
    fun aWrongPatternIsExplained() = run { search, _ ->
        host.problem = HostException("bad_pattern", "unclosed group")
        search.find("(")
        assertEquals(Message(R.string.wrong_regex, "unclosed group"), search.problem)
        host.problem = null
        search.find("x")
        assertNull(search.problem)
    }

    @Test
    fun replacesExactlyWhatIsShown() = run { search, _ ->
        host.found = listOf(matches(a, 3), matches(b, 1))
        search.showReplacement(true)
        search.find("one")
        search.dismiss(search.results[0], search.results[0].matches[1])
        search.replaceAll()
        until { search.done != null }
        val sent = host.replacedFiles.single()
        assertEquals(listOf(listOf(0, 2), listOf(0)), sent.map { file -> file.matches.map { it.number } })
        assertEquals(3, search.done!!.matches)
        assertTrue(search.results.isEmpty())
        search.undo()
        until { host.undone.isNotEmpty() && !search.isRunning && search.results.isNotEmpty() }
        assertNull(search.done)
        assertEquals(listOf("id"), host.undone)
    }

    @Test
    fun changedFilesStayInTheList() = run { search, _ ->
        host.found = listOf(matches(a, 1), matches(b, 1))
        host.failed = mapOf(b to "conflict")
        search.showReplacement(true)
        search.find("one")
        search.replaceAll()
        until { search.done != null }
        assertEquals(1, search.done!!.files)
        assertEquals(listOf(b), search.results.map { it.path })
        assertEquals(Message(R.string.changed_since_search, 1), notices.current!!.message)
    }

    @Test
    fun unsavedTextIsSearchedAndChangedInTheEditor() = run { search, editors ->
        files["/p/a.rs"] = "one"
        editors.open(a, keep = true)
        val file = editors.active!!
        until { file.text != null }
        val text = file.text as FakeText
        text.type(" one")
        editors.onChanged(file)
        host.found = listOf(matches(a, 1))
        search.showReplacement(true)
        search.onReplacement(TextFieldValue("two"))
        search.find("one")
        assertNull(search.results.single().version)
        assertEquals(2, search.matchCount)

        // The text has changed since the search.
        text.type("!")
        search.replaceAll()
        until { notices.current != null }
        assertEquals("one one!", text.text)

        search.find("on")
        search.find("one")
        search.replace(search.results.single(), search.results.single().matches[1])
        until { search.done != null }
        assertEquals("one two!", text.text)
        assertTrue(host.replacedFiles.isEmpty())
        search.undo()
        until { text.text == "one one!" }
        assertTrue(file.isDirty)
    }

    @Test
    fun longLinesStartNearTheMatch() {
        val text = "x".repeat(40) + "one" + "y"
        val (narrow, range) = narrowed(TextMatch(0, 1, 41, text, 40, 43))
        assertEquals("one", narrow.substring(range))
        assertTrue(narrow.startsWith("…x"))
        assertEquals("one", narrowed(match(0)).first)
    }

    @Test
    fun readsTheOutputOfTheHost() {
        val found = mutableListOf<FileMatches>()
        val lines = Lines { found += fileMatches(root, JSONObject(it)) }
        val line = """{"path":"a.rs","version":{"size":3,"hash":"ab"},"matches":[""" +
            """{"line":2,"column":3,"end_line":2,"end_column":6,"text":"é one","start":2,"end":5}]}""" + "\n"
        (line + line).toByteArray().toList().chunked(7).forEach { lines.take(it.toByteArray()) }
        assertEquals(2, found.size)
        assertEquals(a, found[0].path)
        assertEquals(TextMatch(0, 2, 3, "é one", 2, 5), found[0].matches.single())
        val answer = """{"files":0,"matches":0,"failed":[{"path":"a.rs","error":{"code":"conflict","message":""}}]}"""
        val result = replaced(root, JSONObject(answer))
        assertNull(result.id)
        assertEquals(mapOf(a to "conflict"), result.failed)
    }
}
