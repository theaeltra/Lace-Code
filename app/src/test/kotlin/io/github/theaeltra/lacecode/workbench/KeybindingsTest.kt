package io.github.theaeltra.lacecode.workbench

import android.view.KeyEvent
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeybindingsTest {
    private val save = shortcutOf("ctrl+s")!!
    private val other = shortcutOf("alt+f5")!!

    @Test
    fun namesAreThoseOfVsCode() {
        val shortcut = shortcutOf("Ctrl+Shift+PageDown")!!
        assertEquals(KeyEvent.KEYCODE_PAGE_DOWN, shortcut.keyCode)
        assertEquals("ctrl+shift+pagedown", nameOf(shortcut))
        assertEquals("ctrl+/", nameOf(shortcutOf("ctrl+/")!!))
        assertNull(shortcutOf("ctrl+k ctrl+s"))
        assertNull(shortcutOf("cmd+p"))
        assertNull(shortcutOf(""))
        assertFalse(shortcutOf("shift+a")!!.leavesTyping)
        assertTrue(shortcutOf("f3")!!.leavesTyping)
    }

    @Test
    fun aChangeCanBeTakenBack() {
        val changed = Keybindings().change("save", save, other)
        assertTrue(changed.of("save", save)!!.shortcut!!.isSame(other))
        val again = Keybindings.read(changed.text())
        assertTrue(again.of("save", save)!!.shortcut!!.isSame(other))
        val removed = again.change("save", save, null)
        assertNotNull(removed.of("save", save))
        assertNull(removed.of("save", save)!!.shortcut)
        val usual = removed.change("save", save, save)
        assertNull(usual.of("save", save))
        assertEquals(0, JSONArray(usual.text()).length())
    }

    @Test
    fun entriesThatLaceCannotFollowAreKept() {
        val text = """[
            // from VS Code
            {"key": "ctrl+k ctrl+s", "command": "save"},
            {"key": "f5", "command": "save", "when": "debug"},
        ]"""
        val bindings = Keybindings.read(text)
        assertNull(bindings.of("save", save))
        val changed = JSONArray(bindings.change("close", null, other).text())
        assertEquals(3, changed.length())
        assertEquals("debug", changed.getJSONObject(1).getString("when"))
        assertNull(Keybindings.read("nonsense").of("save", save))
    }

    @Test
    fun ownShortcutsWinAndEditorCommandsNeedTheEditor() {
        val usual = WorkbenchCommand("save", 0, save) {}
        val own = WorkbenchCommand("find", 0, other) {}.with(Chosen(save))
        assertEquals("find", findPress(listOf(usual, own), isEditing = false, save::isSame)?.command?.id)

        val comment = WorkbenchCommand("comment", 0, shortcutOf("ctrl+/")!!.copy(inEditor = true)) {}
            .with(Chosen(other))
        assertNull(findPress(listOf(comment), isEditing = false, other::isSame))
        assertEquals("comment", findPress(listOf(comment), isEditing = true, other::isSame)?.command?.id)
    }

    @Test
    fun keysTakenFromACommandDoNothingInTheEditor() {
        val slash = shortcutOf("ctrl+/")!!
        val comment = WorkbenchCommand("comment", 0, slash.copy(inEditor = true)) {}.with(Chosen(null))
        val press = findPress(listOf(comment), isEditing = true, slash::isSame)
        assertNotNull(press)
        assertNull(press!!.command)
        assertNull(findPress(listOf(comment), isEditing = false, slash::isSame))
    }
}
