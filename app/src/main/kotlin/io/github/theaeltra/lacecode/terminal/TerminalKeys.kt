package io.github.theaeltra.lacecode.terminal

import android.view.KeyEvent

/** In the order of the native numbers. */
internal enum class TerminalKey {
    Enter, Tab, Escape, Backspace, Insert, Delete, Up, Down, Right, Left, Home, End, PageUp, PageDown,
    F1, F2, F3, F4, F5, F6, F7, F8, F9, F10, F11, F12,
}

internal const val SHIFT = 1
internal const val ALT = 2
internal const val CTRL = 4

/** The key of an Android key code, or null when it types text. */
internal fun terminalKey(keyCode: Int): TerminalKey? = when (keyCode) {
    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> TerminalKey.Enter
    KeyEvent.KEYCODE_TAB -> TerminalKey.Tab
    KeyEvent.KEYCODE_ESCAPE -> TerminalKey.Escape
    KeyEvent.KEYCODE_DEL -> TerminalKey.Backspace
    KeyEvent.KEYCODE_INSERT -> TerminalKey.Insert
    KeyEvent.KEYCODE_FORWARD_DEL -> TerminalKey.Delete
    KeyEvent.KEYCODE_DPAD_UP -> TerminalKey.Up
    KeyEvent.KEYCODE_DPAD_DOWN -> TerminalKey.Down
    KeyEvent.KEYCODE_DPAD_RIGHT -> TerminalKey.Right
    KeyEvent.KEYCODE_DPAD_LEFT -> TerminalKey.Left
    KeyEvent.KEYCODE_MOVE_HOME -> TerminalKey.Home
    KeyEvent.KEYCODE_MOVE_END -> TerminalKey.End
    KeyEvent.KEYCODE_PAGE_UP -> TerminalKey.PageUp
    KeyEvent.KEYCODE_PAGE_DOWN -> TerminalKey.PageDown
    in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 ->
        TerminalKey.entries[TerminalKey.F1.ordinal + keyCode - KeyEvent.KEYCODE_F1]
    else -> null
}

/** Turns [before] into [after] in a terminal: how many characters to delete, and what to type then. */
internal fun retype(before: String, after: String): Pair<Int, String> {
    var kept = before.commonPrefixWith(after).length
    if (kept > 0 && before[kept - 1].isHighSurrogate()) kept--
    return before.codePointCount(kept, before.length) to after.substring(kept)
}
