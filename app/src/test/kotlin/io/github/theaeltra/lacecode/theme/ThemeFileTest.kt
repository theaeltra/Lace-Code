package io.github.theaeltra.lacecode.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ThemeFileTest {
    private fun read(vararg files: Pair<String, String>, path: String = "themes/a.json"): ThemeData {
        val all = files.toMap()
        return readTheme(path) { all[it] ?: throw ThemeProblem("no $it") }
    }

    @Test
    fun colorsAreReadInEveryForm() {
        assertEquals(Color(0xFFAABBCC), parseColor("#abc"))
        assertEquals(Color(0xDDAABBCC), parseColor("#abcd"))
        assertEquals(Color(0xFF123456), parseColor("#123456"))
        assertEquals(Color(0x78123456), parseColor("#12345678"))
        assertNull(parseColor("red"))
        assertNull(parseColor("#12345"))
        assertNull(parseColor("#12345g"))
    }

    @Test
    fun commentsAndMissingPartsAreFine() {
        val theme = read(
            "themes/a.json" to """
                // A theme
                {
                    "type": "light",
                    "colors": { "editor.background": "#fff", "foreground": null, "x": "oops", },
                    "tokenColors": [
                        { "settings": { "foreground": "#111111" } },
                        { "scope": "comment, string.quoted", "settings": { "foreground": "#222222", "fontStyle": "italic" } },
                        { "scope": ["keyword", "storage"], "settings": { "fontStyle": "" } },
                        { "scope": "", "settings": { "foreground": "#333333" } },
                        { "scope": "broken" },
                    ],
                }
            """,
        )
        assertEquals(ThemeKind.Light, theme.kind)
        assertEquals(mapOf("editor.background" to Color.White), theme.colors)
        assertEquals(
            listOf(emptyList(), listOf("comment", "string.quoted"), listOf("keyword", "storage")),
            theme.rules.map { it.scopes },
        )
        assertEquals("", theme.rules[2].fontStyle)
        assertNull(theme.rules[2].foreground)
    }

    @Test
    fun includedFilesComeFirst() {
        val theme = read(
            "themes/a.json" to """{"include": "../base/b.json", "colors": {"x": "#000000", "gone": "default"}, "tokenColors": [{"scope": "two", "settings": {}}]}""",
            "base/b.json" to """{"type": "dark", "colors": {"x": "#ffffff", "y": "#ffffff", "gone": "#ffffff"}, "tokenColors": [{"scope": "one", "settings": {}}]}""",
        )
        assertEquals(ThemeKind.Dark, theme.kind)
        assertEquals(mapOf("x" to Color.Black, "y" to Color.White), theme.colors)
        assertEquals(listOf(listOf("one"), listOf("two")), theme.rules.map { it.scopes })
    }

    @Test
    fun loopsAndForeignFilesAreRefused() {
        assertThrows(ThemeProblem::class.java) {
            read("themes/a.json" to """{"include": "b.json"}""", "themes/b.json" to """{"include": "./a.json"}""")
        }
        assertThrows(ThemeProblem::class.java) { read("themes/a.json" to """{"include": "../../secret.json"}""") }
        assertThrows(ThemeProblem::class.java) { read("themes/a.json" to "{ no json") }
        assertThrows(ThemeProblem::class.java) { read("themes/a.json" to "[".repeat(200_000)) }
    }

    @Test
    fun propertyListsAreRead() {
        val theme = read(
            "themes/a.json" to """{"tokenColors": "./a.tmTheme"}""",
            "themes/a.tmTheme" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
                <plist version="1.0"><dict>
                  <key>name</key><string>A &amp; B</string>
                  <key>settings</key><array>
                    <dict><key>settings</key><dict>
                      <key>background</key><string>#101010</string><key>caret</key><string>#ff0000</string>
                    </dict></dict>
                    <dict><key>scope</key><string>comment, string</string><key>settings</key><dict>
                      <key>foreground</key><string>#00ff00</string>
                    </dict></dict>
                  </array>
                </dict></plist>
            """.trim(),
        )
        assertEquals(Color(0xFF101010), theme.colors["editor.background"])
        assertEquals(Color.Red, theme.colors["editorCursor.foreground"])
        assertEquals(Color.Green, theme.rules.last().foreground)
        assertEquals(listOf("comment", "string"), theme.rules.last().scopes)
        assertThrows(ThemeProblem::class.java) {
            read("themes/a.json" to """<!DOCTYPE p [<!ENTITY a "b">]><plist><dict><key>&a;</key><string/></dict></plist>""")
        }
    }
}
