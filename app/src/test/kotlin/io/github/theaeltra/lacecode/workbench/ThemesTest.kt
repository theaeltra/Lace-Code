package io.github.theaeltra.lacecode.workbench

import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemesTest {
    private val notices = Notices()
    private val saved = mutableListOf<ThemeChoice>()

    private fun run(
        read: (String) -> String = { File("src/main/assets/themes", it).readText() },
        test: suspend (Themes) -> Unit,
    ) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            test(Themes(scope, Dispatchers.IO, notices, read, isSystemDark = true, onChosen = saved::add))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aChosenThemeIsUsedAndStored() = run { themes ->
        themes.start(ThemeChoice())
        assertEquals("lace-dark", themes.current.id)
        themes.choose("lace-light")
        until { themes.current.id == "lace-light" }
        assertTrue(themes.current.colors.isLight)
        assertEquals(listOf(ThemeChoice(theme = "lace-light")), saved)
    }

    @Test
    fun theChosenThemeIsThereAtTheStart() = run { themes ->
        themes.start(ThemeChoice(theme = "high-contrast-dark"))
        assertEquals("high-contrast-dark", themes.current.id)
        assertNull(notices.current)
    }

    @Test
    fun thePhoneDecidesWhenAsked() = run { themes ->
        themes.start(ThemeChoice(theme = "lace-light"))
        themes.followSystem(true)
        until { themes.current.id == "lace-dark" }
        themes.choose("high-contrast-dark")
        until { themes.current.id == "high-contrast-dark" }
        themes.onSystem(isDark = false)
        until { themes.current.id == "lace-light" }
        assertEquals("high-contrast-dark", themes.choice.dark)
        themes.followSystem(false)
        assertEquals("lace-light", themes.chosen)
    }

    @Test
    fun aMissingThemeGivesTheUsualOne() = run(read = { throw FileNotFoundException(it) }) { themes ->
        themes.start(ThemeChoice(theme = "lace-light"))
        assertEquals("lace-dark", themes.current.id)
        assertEquals(1, listOfNotNull(notices.current).size)
        assertEquals("the choice is kept", "lace-light", themes.chosen)
    }
}
