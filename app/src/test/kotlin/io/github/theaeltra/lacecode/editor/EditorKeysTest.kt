package io.github.theaeltra.lacecode.editor

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EditorKeysTest {
    private fun action(key: Int, ctrl: Boolean = false, shift: Boolean = false, alt: Boolean = false) =
        keyAction(key, ctrl, shift, alt)

    @Test
    fun arrowsMoveAndShiftSelects() {
        assertEquals(KeyAction.Move(Motion.Left, extend = false), action(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(
            KeyAction.Move(Motion.WordRight, extend = true),
            action(KeyEvent.KEYCODE_DPAD_RIGHT, ctrl = true, shift = true),
        )
        assertEquals(
            KeyAction.Move(Motion.DocumentEnd, extend = false),
            action(KeyEvent.KEYCODE_MOVE_END, ctrl = true),
        )
        assertEquals(
            KeyAction.Move(Motion.Down, extend = false, page = true),
            action(KeyEvent.KEYCODE_PAGE_DOWN),
        )
    }

    @Test
    fun lettersAreShortcutsOnlyWithCtrl() {
        assertNull(action(KeyEvent.KEYCODE_C))
        assertNull(action(KeyEvent.KEYCODE_Z, shift = true))
        assertEquals(KeyAction.Copy, action(KeyEvent.KEYCODE_C, ctrl = true))
        assertEquals(KeyAction.Run(Command.Undo), action(KeyEvent.KEYCODE_Z, ctrl = true))
        assertEquals(KeyAction.Run(Command.Redo), action(KeyEvent.KEYCODE_Z, ctrl = true, shift = true))
    }

    @Test
    fun linesMoveWithAlt() {
        assertEquals(KeyAction.Run(Command.MoveLinesUp), action(KeyEvent.KEYCODE_DPAD_UP, alt = true))
        assertEquals(KeyAction.Run(Command.CopyLinesDown), action(KeyEvent.KEYCODE_DPAD_DOWN, shift = true, alt = true))
        assertEquals(KeyAction.Run(Command.AddCursorBelow), action(KeyEvent.KEYCODE_DPAD_DOWN, ctrl = true, alt = true))
    }

    @Test
    fun symbolsAreTypedWithoutCtrl() {
        assertNull(action(KeyEvent.KEYCODE_LEFT_BRACKET, shift = true))
        assertNull(action(KeyEvent.KEYCODE_SLASH))
        assertNull(action(KeyEvent.KEYCODE_K, ctrl = true))
        assertEquals(KeyAction.Run(Command.Outdent), action(KeyEvent.KEYCODE_LEFT_BRACKET, ctrl = true))
        assertEquals(KeyAction.Run(Command.Fold), action(KeyEvent.KEYCODE_LEFT_BRACKET, ctrl = true, shift = true))
        assertEquals(KeyAction.Run(Command.Outdent), action(KeyEvent.KEYCODE_TAB, shift = true))
        assertEquals(KeyAction.Run(Command.InsertLineBelow), action(KeyEvent.KEYCODE_ENTER, ctrl = true))
    }

    @Test
    fun altIsLeftToOthers() {
        assertNull(action(KeyEvent.KEYCODE_DPAD_LEFT, alt = true))
    }
}
