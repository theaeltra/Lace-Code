package io.github.theaeltra.lacecode.settings

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsTest {
    @Test
    fun wrongValuesGiveTheUsualOnes() {
        val values = SettingValues(
            JSONObject("""{"editor.fontSize": 900, "editor.tabSize": "x", "editor.insertSpaces": false}"""),
        )
        assertEquals(Settings.FontSize.default, values[Settings.FontSize])
        assertEquals(Settings.TabSize.default, values[Settings.TabSize])
        assertFalse(values[Settings.InsertSpaces])
        assertTrue(values.isWrong(Settings.FontSize))
        assertTrue(values.isWrong(Settings.TabSize))
        assertFalse(values.isWrong(Settings.InsertSpaces))
        assertFalse(values.isWrong(Settings.WordWrap))
    }

    @Test
    fun aProjectSetsEditorValuesButNeverACommand() {
        val values = SettingValues(
            own = JSONObject("""{"editor.tabSize": 8, "lace.agent.command": "mine"}"""),
            project = JSONObject(
                """{"editor.tabSize": 2, "lace.agent.command": "theirs", "lace.agent.terminalCommand": "theirs"}""",
            ),
        )
        assertEquals(2, values[Settings.TabSize])
        assertTrue(values.isFromProject(Settings.TabSize))
        assertEquals("mine", values[Settings.AgentCommand])
        assertEquals(Settings.TerminalAgent.default, values[Settings.TerminalAgent])
        assertFalse(values.isFromProject(Settings.AgentCommand))
        assertTrue(Settings.all.filter { it.countsInProjects }.all { it.key.startsWith("editor.") })
    }

    @Test
    fun everySettingHasItsOwnKeyAndAUsableDefault() {
        assertEquals(Settings.all.size, Settings.all.map { it.key }.toSet().size)
        for (setting in Settings.all) assertEquals(setting.key, setting.default, setting.read(setting.default))
    }
}
