package io.github.theaeltra.lacecode.extension

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SnippetsTest {
    @Test
    fun filesAreReadAsInVsCode() {
        val text = """{
            // A comment, and a comma at the end.
            "For": {"prefix": ["for", "fori"], "body": ["for (${'$'}1) {", "}"], "description": "A loop"},
            "Log": {"prefix": "log", "body": "log()", "scope": "javascript, typescript"},
            "No body": {"prefix": "x"},
            "Wrong": 3,
        }"""
        assertEquals(
            listOf(
                Snippet("For", listOf("for", "fori"), "for (${'$'}1) {\n}", "A loop"),
                Snippet("Log", listOf("log"), "log()", null, setOf("javascript", "typescript")),
            ),
            readSnippets(text).sortedBy { it.name },
        )
        assertThrows(ExtensionProblem::class.java) { readSnippets("[") }
    }

    @Test
    fun theLongestWholePrefixWins() {
        val loop = Snippet("loop", listOf("for"), "a", null)
        val each = Snippet("each", listOf("async for"), "b", null)
        val tag = Snippet("tag", listOf("!"), "c", null)
        val all = listOf(loop, each, tag)
        assertEquals(loop to "for", snippetAtEnd("  for", all))
        assertEquals(each to "async for", snippetAtEnd("async for", all))
        assertEquals(tag to "!", snippetAtEnd("a!", all))
        assertNull(snippetAtEnd("xfor", all))
        assertNull(snippetAtEnd("fo", all))
        assertNull(snippetAtEnd("", all))
    }

    @Test
    fun languageRulesKeepWhatLaceCanUse() {
        val rules = readLanguageRules(
            """{
                "comments": {"lineComment": {"comment": "//"}, "blockComment": ["/*", "*/"]},
                "autoClosingPairs": [["(", ")"], {"open": "'", "close": "'", "notIn": ["string"]}, ["/**", " */"]],
            }""",
        )
        assertEquals(LanguageRules("//", "/*" to "*/", listOf("()", "''")), rules)
        assertEquals("{}", readLanguageRules("{}").json())
        assertThrows(ExtensionProblem::class.java) { readLanguageRules("no") }
    }
}
