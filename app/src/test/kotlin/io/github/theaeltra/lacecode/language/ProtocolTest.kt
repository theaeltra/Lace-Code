package io.github.theaeltra.lacecode.language

import io.github.theaeltra.lacecode.host.HostPath
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val RANGE = """{"start": {"line": 1, "character": 2}, "end": {"line": 1, "character": 5}}"""

class ProtocolTest {
    private val span = Span(Point(1, 2), Point(1, 5))

    @Test
    fun onlyFilesHavePaths() {
        assertEquals(HostPath("/a b/é.rs"), pathOf("file:///a%20b/%C3%A9.rs"))
        assertNull(pathOf("https://example.com/a"))
    }

    @Test
    fun problemsKeepTheirPlaceAndWeight() {
        val found = diagnosticsOf(
            JSONArray(
                """[
                    {"range": $RANGE, "message": "bad", "source": "rustc", "code": 12},
                    {"range": $RANGE, "severity": 2, "message": "odd"},
                    {"range": $RANGE, "severity": 4, "message": "unused", "tags": [1]},
                    {"message": "no range"}
                ]""",
            ),
        )
        assertEquals(listOf(Severity.Error, Severity.Warning, Severity.Hint), found.map { it.severity })
        assertEquals("12", found[0].code)
        assertEquals(span, found[0].span)
        assertArrayEquals(
            intArrayOf(1, 2, 1, 5, 0, 1, 2, 1, 5, 1, 1, 2, 1, 5, 4),
            numbersOf(found),
        )
        assertTrue(diagnosticsOf(null).isEmpty())
    }

    @Test
    fun suggestionsComeInSeveralShapes() {
        val list = suggestionsOf(
            JSONObject(
                """{"isIncomplete": true, "items": [
                    {"label": "one", "textEdit": {"range": $RANGE, "newText": "one(${"$"}0)"}, "insertTextFormat": 2},
                    {"label": "two", "insertText": "2", "sortText": "a", "filterText": "zwei"},
                    {"kind": 1}
                ]}""",
            ),
        )
        assertTrue(list.isIncomplete)
        val (one, two) = list.items
        assertEquals(2, list.items.size)
        assertEquals("one(${"$"}0)", one.insert)
        assertTrue(one.isSnippet)
        assertEquals(span, one.span)
        assertEquals(listOf("2", "a", "zwei"), listOf(two.insert, two.order, two.filter))
        assertEquals(1, suggestionsOf(JSONArray("""[{"label": "a"}]""")).items.size)
        assertTrue(suggestionsOf(null).items.isEmpty())
    }

    @Test
    fun placesAndTextsComeInSeveralShapes() {
        val place = Place(HostPath("/a"), span)
        assertEquals(listOf(place), placesOf(JSONObject("""{"uri": "file:///a", "range": $RANGE}""")))
        assertEquals(
            listOf(place),
            placesOf(JSONArray("""[{"targetUri": "file:///a", "targetRange": $RANGE, "targetSelectionRange": $RANGE}]""")),
        )
        assertTrue(placesOf(null).isEmpty())
        assertEquals("**a**", infoOf(JSONObject("""{"contents": {"kind": "markdown", "value": "**a**"}}""")))
        assertTrue(infoOf(JSONObject("""{"contents": [{"language": "rust", "value": "fn a()"}, "text"]}""")).startsWith("```rust\nfn a()\n```"))
        assertEquals("", infoOf(null))
    }

    @Test
    fun theCurrentParameterIsMarked() {
        val help = JSONObject(
            """{"signatures": [{"label": "f(a, b)", "parameters": [{"label": "a"}, {"label": [5, 6]}]}],
                "activeParameter": 1}""",
        )
        assertEquals(Signature("f(a, b)", 5..5), signatureOf(help))
        assertEquals(Signature("f(a, b)", 2..2), signatureOf(help.put("activeParameter", 0)))
        assertNull(signatureOf(JSONObject("""{"signatures": []}""")))
    }

    @Test
    fun changesThatMoveFilesAreRefused() {
        val edit = """[{"range": $RANGE, "newText": "x"}]"""
        val plain = editsOf(JSONObject("""{"changes": {"file:///a": $edit, "file:///b": $edit}}"""))
        assertEquals(setOf("/a", "/b"), plain?.map { it.path.text }?.toSet())
        val listed = editsOf(
            JSONObject("""{"documentChanges": [{"textDocument": {"uri": "file:///a", "version": 3}, "edits": $edit}]}"""),
        )
        assertEquals(3L, listed?.single()?.version)
        assertNull(editsOf(JSONObject("""{"documentChanges": [{"kind": "delete", "uri": "file:///a"}]}""")))
        assertNull(editsOf(JSONObject("""{"changes": {"https://example.com": $edit}}""")))
    }

    @Test
    fun preferredFixesComeFirst() {
        val fixes = fixesOf(
            JSONArray(
                """[
                    {"title": "a", "edit": {}},
                    {"title": "b", "edit": {}, "isPreferred": true},
                    {"title": "c", "disabled": {"reason": "no"}},
                    {"title": "d", "command": "run", "arguments": []}
                ]""",
            ),
        )
        assertEquals(listOf("b", "a", "d"), fixes.map { it.title })
        assertEquals("run", fixes.last().command?.getString("command"))
    }

    @Test
    fun abilitiesAreReadFromBothForms() {
        val short = Abilities(JSONObject("""{"textDocumentSync": 1, "hoverProvider": true, "renameProvider": false}"""))
        assertTrue(short.sendsWholeText)
        assertTrue(short.has("hoverProvider"))
        assertFalse(short.has("renameProvider"))
        assertFalse(short.completes)
        val long = Abilities(
            JSONObject(
                """{"textDocumentSync": {"openClose": true, "change": 2, "save": {"includeText": true}},
                    "completionProvider": {"triggerCharacters": ["."], "resolveProvider": true}}""",
            ),
        )
        assertFalse(long.sendsWholeText)
        assertEquals(true, long.savesWithText)
        assertEquals(setOf("."), long.completionTriggers)
        assertTrue(long.resolvesCompletion)
        assertFalse(Abilities(JSONObject()).wantsChanges)
        assertNull(Abilities(JSONObject()).savesWithText)
    }

    @Test
    fun everyLanguageHasOneServer() {
        val languages = KNOWN_SERVERS.flatMap { it.languages }
        assertEquals(languages.size, languages.toSet().size)
        assertEquals("rust-analyzer", knownServer("rust")?.id)
        assertNull(knownServer(null))
        KNOWN_SERVERS.forEach { it.options() }
    }
}
