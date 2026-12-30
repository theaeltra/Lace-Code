package io.github.theaeltra.lacecode.theme

import androidx.compose.ui.graphics.Color
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkbenchDefaultsTest {
    @Test
    fun everyKindHasEveryColorOfTheApp() {
        for (kind in ThemeKind.entries) {
            val colors = workbenchColors(kind, emptyMap())
            assertEquals("$kind", emptySet<String>(), LaceDark.colors.ids - colors.ids)
            assertEquals(kind.isLight, colors.isLight)
        }
    }

    @Test
    fun colorsOfTheThemeAreKeptAndPassedOn() {
        val colors = workbenchColors(
            ThemeKind.Dark,
            mapOf("editor.background" to Color(0xFF282A36), "editorIndentGuide.background" to Color.Red),
        )
        assertEquals(Color(0xFF282A36), colors["editor.background"])
        assertEquals(Color(0xFF282A36), colors["tab.activeBackground"])
        assertEquals(Color(0xFF282A36), colors["terminal.background"])
        assertEquals(Color.Red, colors["editorIndentGuide.background1"])
        assertEquals(Color(0xFF252526), colors["sideBar.background"])
    }

    @Test
    fun surfacesLetNothingShineThrough() {
        val colors = workbenchColors(
            ThemeKind.Light,
            mapOf("sideBar.background" to Color(0x80000000), "editor.background" to Color.White),
        )
        assertEquals(1f, colors["sideBar.background"].alpha, 0f)
        assertEquals(0.5f, colors["sideBar.background"].red, 0.01f)
    }

    @Test
    fun textOfTheAppStaysReadable() {
        val colors = workbenchColors(
            ThemeKind.Dark,
            mapOf(
                "button.background" to Color.White,
                "button.foreground" to Color(0xFFEEEEEE),
                "sideBar.background" to Color.Black,
                "foreground" to Color(0xFF0A0A0A),
                "menu.background" to Color(0xFFDDDDDD),
            ),
        )
        assertEquals(Color.Black, colors["button.foreground"])
        assertTrue(contrast(colors["foreground"], Color.Black) >= 4.5f)
        assertTrue(contrast(colors["foreground"], colors["menu.background"]) >= 4.5f)
    }

    @Test
    fun theThemesOfTheAppLoadAndCanBeRead() {
        val themes = themesOfTheApp()
        for (theme in themes) {
            val colors = theme.colors
            assertEquals(theme.kind.isLight, colors.isLight)
            val pairs = listOf(
                "foreground" to "sideBar.background",
                "foreground" to "menu.background",
                "foreground" to "editor.background",
                "descriptionForeground" to "sideBar.background",
                "button.foreground" to "button.background",
                "tab.inactiveForeground" to "tab.inactiveBackground",
                "statusBar.foreground" to "statusBar.background",
                "terminal.foreground" to "terminal.background",
            )
            for ((text, surface) in pairs) {
                val value = contrast(colors[text], colors[surface])
                assertTrue("${theme.id}: $text has only $value", value >= 4.4f)
            }
            for (scope in listOf("comment", "string", "keyword", "entity.name.function", "variable", "source")) {
                val value = contrast(theme.tokens[scope].color, colors["editor.background"])
                assertTrue("${theme.id}: $scope has only $value", value >= 3f)
            }
        }
        val light = themes.first { it.id == "lace-light" }
        assertEquals(Color(0xFF6E7781), light.tokens["comment"].color)
        assertEquals(Color(0xFF0A3069), light.tokens["string"].color)
    }

    @Test
    fun textOnTheGradientBehindTheCardsCanBeRead() {
        for (theme in themesOfTheApp()) {
            val colors = theme.colors
            val shades = colors.frameColors(colors["button.background"])
            assertEquals("${theme.id}: flat", colors.hasOutlines, shades.distinct().size == 1)
            val least = listOf(
                "titleBar.activeForeground" to 4.4f,
                "statusBar.foreground" to 4.4f,
                "activityBar.inactiveForeground" to 3f,
            )
            for ((text, needed) in least) {
                for (shade in shades) {
                    val value = contrast(colors[text], shade)
                    assertTrue("${theme.id}: $text has only $value", value >= needed)
                }
            }
        }
    }

    @Test
    fun theGradientStopsWhereTextWouldGetHardToRead() {
        val base = Color(0xFF202020)
        val shades = backdropColors(base, Color.White, listOf(Color(0xFF777777)), isLight = false)
        assertEquals(listOf(base, base, base), shades)
    }

    @Test
    fun aBarWithItsOwnColorIsNotPartOfTheFrame() {
        val colors = workbenchColors(
            ThemeKind.Dark,
            mapOf(
                "titleBar.activeBackground" to Color(0xFF3C3C3C),
                "activityBar.background" to Color(0xFF333333),
                "statusBar.background" to Color(0xFF007ACC),
            ),
        )
        assertTrue(colors.isFrame("activityBar.background"))
        assertFalse(colors.isFrame("statusBar.background"))
    }

    @Test
    fun aLoudBorderBecomesAQuietEdge() {
        val surface = Color(0xFF282A36)
        val edge = quietEdge(Color(0xFFBD93F9), surface)
        assertTrue(edge.alpha > 0)
        assertTrue(contrast(edge, surface) <= 1.5f)
    }

    @Test
    fun aQuietBorderStaysAsItIs() {
        val border = Color(0xFF2A2B2C)
        assertEquals(border, quietEdge(border, Color(0xFF191A1B)))
        assertEquals(Color.Transparent, quietEdge(Color.Transparent, Color(0xFF191A1B)))
    }

    private fun themesOfTheApp() =
        BUILT_IN_THEMES.map { theme -> theme.load { File("src/main/assets/themes", it).readText() } } + LaceDark
}
