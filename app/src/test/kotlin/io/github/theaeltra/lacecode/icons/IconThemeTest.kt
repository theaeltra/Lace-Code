package io.github.theaeltra.lacecode.icons

import androidx.compose.ui.graphics.Color
import io.github.theaeltra.lacecode.theme.ThemeKind
import io.github.theaeltra.lacecode.theme.ThemeProblem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class IconThemeTest {
    private val theme = IconTheme.read(
        "./dist/icons.json",
        """{
            // Comments are allowed.
            "iconDefinitions": {
                "file": {"iconPath": "./../icons/file.svg"},
                "json": {"iconPath": "json.svg"},
                "json_light": {"iconPath": "json_light.svg"},
                "package": {"iconPath": "package.svg"},
                "workflow": {"iconPath": "workflow.svg"},
                "test": {"iconPath": "test.svg"},
                "ts": {"iconPath": "ts.svg"},
                "rust": {"iconPath": "rust.svg"},
                "folder": {"iconPath": "folder.svg"},
                "open": {"iconPath": "open.svg"},
                "src": {"iconPath": "src.svg"},
                "src_open": {"iconPath": "src_open.svg"},
                "root": {"iconPath": "root.svg"},
            },
            "file": "file",
            "folder": "folder",
            "folderExpanded": "open",
            "rootFolder": "root",
            "fileNames": {"Package.json": "package", "workflows/ci.yml": "workflow"},
            "fileExtensions": {"json": "json", "ts": "ts", "test.ts": "test", "gone": "missing"},
            "languageIds": {"rust": "rust"},
            "folderNames": {"src": "src", "docs": "src"},
            "folderNamesExpanded": {"src": "src_open"},
            "light": {"fileExtensions": {"json": "json_light"}},
        }""",
    )

    private fun file(name: String, parent: String? = null, kind: ThemeKind = ThemeKind.Dark) =
        (theme.file(name, parent, languageId(name), kind) as Icon.Picture?)?.path

    private fun folder(name: String, isExpanded: Boolean, isRoot: Boolean = false) =
        (theme.folder(name, isExpanded, isRoot, ThemeKind.Dark) as Icon.Picture?)?.path

    @Test
    fun theMostSpecificNameWins() {
        assertEquals("dist/workflow.svg", file("ci.yml", "workflows"))
        assertEquals("icons/file.svg", file("ci.yml", "other"))
        assertEquals("dist/package.svg", file("PACKAGE.JSON"))
        assertEquals("dist/test.svg", file("a.test.ts"))
        assertEquals("dist/ts.svg", file("a.other.ts"))
        assertEquals("dist/rust.svg", file("main.rs"))
        assertEquals("icons/file.svg", file("README"))
        assertEquals("an unknown icon is passed over", "icons/file.svg", file("a.gone"))
    }

    @Test
    fun lightThemesHaveTheirOwnIcons() {
        assertEquals("dist/json_light.svg", file("a.json", kind = ThemeKind.Light))
        assertEquals("dist/json.svg", file("a.json", kind = ThemeKind.Dark))
        assertEquals("dist/json.svg", file("a.json", kind = ThemeKind.HighContrastLight))
        assertEquals("dist/ts.svg", file("a.ts", kind = ThemeKind.Light))
    }

    @Test
    fun foldersOpenAndClose() {
        assertEquals("dist/src.svg", folder("SRC", isExpanded = false))
        assertEquals("dist/src_open.svg", folder("src", isExpanded = true))
        assertEquals("dist/src.svg", folder("docs", isExpanded = true))
        assertEquals("dist/folder.svg", folder("x", isExpanded = false))
        assertEquals("dist/open.svg", folder("x", isExpanded = true))
        assertEquals("dist/root.svg", folder("src", isExpanded = false, isRoot = true))
    }

    @Test
    fun lettersComeFromAFont() {
        val seti = IconTheme.read(
            "icons/seti.json",
            """{
                "fonts": [{"id": "seti", "src": [{"path": "./seti.woff", "format": "woff"}], "size": "150%"}],
                "iconDefinitions": {
                    "_r": {"fontCharacter": "\\E001", "fontColor": "#498ba7"},
                    "_x": {"fontCharacter": "x", "fontSize": "100%"}
                },
                "file": "_x",
                "languageIds": {"rust": "_r"}
            }""",
        )
        assertEquals(
            Icon.Letter("icons/seti.woff", "\uE001", Color(0xFF498BA7), 1.5f),
            seti.file("a.rs", null, "rust", ThemeKind.Dark),
        )
        assertEquals(Icon.Letter("icons/seti.woff", "x", null, 1f), seti.file("a", null, null, ThemeKind.Dark))
        assertNull(seti.folder("src", isExpanded = false, isRoot = false, kind = ThemeKind.Dark))
    }

    @Test
    fun pathsStayInsideTheExtension() {
        assertThrows(ThemeProblem::class.java) {
            IconTheme.read("icons/a.json", """{"iconDefinitions": {"a": {"iconPath": "../../b.svg"}}}""")
        }
        assertThrows(ThemeProblem::class.java) { IconTheme.read("a.json", "[") }
        assertTrue(IconTheme.read("a.json", "{}").isEmpty)
    }
}
