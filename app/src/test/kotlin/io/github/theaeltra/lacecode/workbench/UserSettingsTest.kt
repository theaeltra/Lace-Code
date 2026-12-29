package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.settings.Settings
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UserSettingsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val file by lazy { File(folder.root, "settings.json") }
    private val notices = Notices()
    private var changes = 0

    private fun run(test: suspend (UserSettings) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            test(UserSettings(scope, Dispatchers.IO, file, notices) { changes++ })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun settingsOfOlderVersionsMoveIntoTheFile() = run { settings ->
        settings.start(listOf(Settings.WordWrap to "off", Settings.AgentCommand to "gemini --acp"))
        assertEquals("off", settings.values[Settings.WordWrap])
        assertTrue(file.readText().contains("gemini --acp"))
        assertEquals(0, changes)
    }

    @Test
    fun theFileWinsOverOlderVersions() = run { settings ->
        file.writeText("""{"editor.wordWrap": "on"}""")
        settings.start(listOf(Settings.WordWrap to "off"))
        assertEquals("on", settings.values[Settings.WordWrap])
    }

    @Test
    fun aBrokenFileIsLeftAlone() = run { settings ->
        val broken = "{ \"editor.tabSize\": 2, // mine\n"
        file.writeText(broken)
        settings.start(emptyList())
        assertNotNull(settings.problem)
        settings.set(Settings.TabSize, 8)
        assertEquals(R.string.settings_are_broken, notices.current?.message?.id)
        assertEquals(broken, file.readText())

        assertNull(settings.take("{ \"editor.tabSize\": 2 }"))
        assertNull(settings.problem)
        assertEquals(2, settings.values[Settings.TabSize])
        until { file.readText() == "{ \"editor.tabSize\": 2 }" }
    }

    @Test
    fun changesKeepCommentsAndTheUsualValueLeavesNoKey() = run { settings ->
        file.writeText("{\n    // mine\n    \"other\": 1\n}\n")
        settings.start(emptyList())
        settings.set(Settings.TabSize, 2)
        until { file.readText().contains("editor.tabSize") }
        assertTrue(file.readText().contains("// mine"))
        settings.set(Settings.TabSize, Settings.TabSize.default)
        until { !file.readText().contains("editor.tabSize") }
        assertFalse(settings.values.isSet(Settings.TabSize))
        assertEquals(2, changes)
    }

    @Test
    fun aWrongTextIsNotTaken() = run { settings ->
        settings.start(emptyList())
        settings.set(Settings.TabSize, 2)
        assertNotNull(settings.take("{ nonsense"))
        assertEquals(2, settings.values[Settings.TabSize])
    }
}
