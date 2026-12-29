package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.extension.LanguageRules
import io.github.theaeltra.lacecode.extension.Snippet
import io.github.theaeltra.lacecode.host.HostPath
import java.time.ZoneOffset
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SnippetVariablesTest {
    private val now = ZonedDateTime.of(2026, 3, 7, 4, 5, 6, 0, ZoneOffset.ofHours(7))

    private fun variables(language: String, rules: LanguageRules = LanguageRules()) = snippetVariables(
        SnippetPlace(
            root = HostPath("/home/app"),
            file = HostPath("/home/app/src/main.test.js"),
            line = 3,
            selected = "",
            before = "first\nlet na",
            after = "me = 1\nlast",
            language = language,
            rules = rules,
        ),
        now,
    )

    @Test
    fun placeAndTimeAreNamed() {
        val values = variables("javascript")
        val expected = mapOf(
            "TM_FILENAME" to "main.test.js",
            "TM_FILENAME_BASE" to "main.test",
            "TM_DIRECTORY" to "/home/app/src",
            "RELATIVE_FILEPATH" to "src/main.test.js",
            "WORKSPACE_NAME" to "app",
            "TM_CURRENT_LINE" to "let name = 1",
            "TM_CURRENT_WORD" to "name",
            "TM_LINE_INDEX" to "2",
            "TM_LINE_NUMBER" to "3",
            "CURRENT_YEAR_SHORT" to "26",
            "CURRENT_MONTH_NAME" to "March",
            "CURRENT_DATE" to "07",
            "CURRENT_DAY_NAME_SHORT" to "Sat",
            "CURRENT_TIMEZONE_OFFSET" to "+07:00",
            "LINE_COMMENT" to "//",
        )
        for ((name, value) in expected) assertEquals(name, value, values[name])
        assertEquals(6, values.getValue("RANDOM_HEX").length)
    }

    @Test
    fun commentsComeFromTheExtensionFirst() {
        assertEquals("#", variables("python")["LINE_COMMENT"])
        assertEquals(";;", variables("python", LanguageRules(line = ";;"))["LINE_COMMENT"])
        assertEquals("<!--", variables("html")["BLOCK_COMMENT_START"])
    }

    @Test
    fun snippetsAreFoundByAllWords() {
        val snippet = Snippet("For Loop", listOf("fori"), "x", "Counts up")
        assertTrue(matches(snippet, ""))
        assertTrue(matches(snippet, "count FORI"))
        assertFalse(matches(snippet, "count down"))
    }
}
