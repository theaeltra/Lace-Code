package io.github.theaeltra.lacecode.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsFileTest {
    private val file = """
        // Mine
        {
          "editor.fontSize": 14, // easier to read
          /* unknown to Lace */
          "other.thing": { "a": [1, 2], "b": "}" },
          "editor.wordWrap": "off" // last
        }
    """.trimIndent() + "\n"

    @Test
    fun commentsAndTrailingCommasAreRead() {
        assertEquals(14, readSettings(file).getInt("editor.fontSize"))
        assertEquals("b", readSettings("""{"a": "b",}""").getString("a"))
        assertEquals(0, readSettings(" // nothing yet\n").length())
    }

    @Test
    fun oneValueChangesAndTheRestStays() {
        assertEquals(file.replace("14,", "16,"), withSetting(file, "editor.fontSize", 16))
        assertEquals(file.replace("\"off\"", "\"on\""), withSetting(file, "editor.wordWrap", "on"))
        assertEquals(
            file.replace("{ \"a\": [1, 2], \"b\": \"}\" }", "true"),
            withSetting(file, "other.thing", true),
        )
    }

    @Test
    fun newSettingsGoBehindTheLastOneAndItsComment() {
        assertEquals(
            file.replace("\"off\" // last\n", "\"off\", // last\n  \"editor.tabSize\": 2\n"),
            withSetting(file, "editor.tabSize", 2),
        )
        assertEquals("{\n    \"a\": \"b\\\\/\\\"\"\n}\n", withSetting("", "a", "b\\/\""))
        assertEquals("{\n    \"a\": 1\n}", withSetting("{}", "a", 1))
        assertEquals("{\"a\": 1, \"b\": 2}", withSetting("{\"a\": 1}", "b", 2))
        assertEquals("{\r\n  \"a\": 1,\r\n  \"b\": 2\r\n}", withSetting("{\r\n  \"a\": 1\r\n}", "b", 2))
        assertEquals("// c\n{\n    \"a\": 1\n}\n", withSetting("// c", "a", 1))
    }

    @Test
    fun removingLeavesReadableFiles() {
        assertEquals(
            file.replace("  \"other.thing\": { \"a\": [1, 2], \"b\": \"}\" },\n", ""),
            withSetting(file, "other.thing", null),
        )
        assertEquals("{ // easier", withSetting("{\"a\": 1 // easier\n}", "a", null).lines().first())
        assertEquals(file, withSetting(file, "not.there", null))
        val last = withSetting(file, "editor.wordWrap", null)
        assertEquals(2, readSettings(last).length())
        assertTrue("// last" in last)
    }

    @Test
    fun brokenFilesAreNotTouched() {
        for (broken in listOf("{", "[1]", "{\"a\": 1} x", "{\"a\": \"b}", "{\"a\" 1}")) {
            assertThrows(broken, SettingsProblem::class.java) { withSetting(broken, "a", 2) }
        }
    }
}
