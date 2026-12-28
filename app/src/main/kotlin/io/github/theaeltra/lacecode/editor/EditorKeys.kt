package io.github.theaeltra.lacecode.editor

import android.view.KeyEvent

internal sealed interface KeyAction {
    /** [page] moves by the height of the view instead of one row. */
    data class Move(val motion: Motion, val extend: Boolean, val page: Boolean = false) : KeyAction

    data class Delete(val motion: Motion) : KeyAction

    data class Run(val command: Command) : KeyAction

    data object Cut : KeyAction

    data object Copy : KeyAction

    data object Paste : KeyAction

    data object ClearSelection : KeyAction

    /** The key belongs to the editor but has nothing to do yet. */
    data object Ignore : KeyAction
}

/** VS Code's default shortcuts. Null for keys that type text or belong to someone else. */
internal fun keyAction(keyCode: Int, ctrl: Boolean, shift: Boolean, alt: Boolean): KeyAction? {
    if (alt) return null
    fun move(motion: Motion, withCtrl: Motion = motion) = KeyAction.Move(if (ctrl) withCtrl else motion, shift)
    return when (keyCode) {
        KeyEvent.KEYCODE_DPAD_LEFT -> move(Motion.Left, Motion.WordLeft)
        KeyEvent.KEYCODE_DPAD_RIGHT -> move(Motion.Right, Motion.WordRight)
        KeyEvent.KEYCODE_DPAD_UP -> move(Motion.Up)
        KeyEvent.KEYCODE_DPAD_DOWN -> move(Motion.Down)
        KeyEvent.KEYCODE_MOVE_HOME -> move(Motion.LineStart, Motion.DocumentStart)
        KeyEvent.KEYCODE_MOVE_END -> move(Motion.LineEnd, Motion.DocumentEnd)
        KeyEvent.KEYCODE_PAGE_UP -> KeyAction.Move(Motion.Up, shift, page = true)
        KeyEvent.KEYCODE_PAGE_DOWN -> KeyAction.Move(Motion.Down, shift, page = true)
        KeyEvent.KEYCODE_DEL -> KeyAction.Delete(if (ctrl) Motion.WordLeft else Motion.Left)
        KeyEvent.KEYCODE_FORWARD_DEL -> KeyAction.Delete(if (ctrl) Motion.WordRight else Motion.Right)
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> KeyAction.Run(Command.Newline)
        KeyEvent.KEYCODE_TAB -> when {
            ctrl -> null
            shift -> KeyAction.Ignore
            else -> KeyAction.Run(Command.Tab)
        }
        KeyEvent.KEYCODE_ESCAPE -> KeyAction.ClearSelection
        KeyEvent.KEYCODE_A -> KeyAction.Run(Command.SelectAll).takeIf { ctrl }
        KeyEvent.KEYCODE_X -> KeyAction.Cut.takeIf { ctrl }
        KeyEvent.KEYCODE_C -> KeyAction.Copy.takeIf { ctrl }
        KeyEvent.KEYCODE_V -> KeyAction.Paste.takeIf { ctrl }
        KeyEvent.KEYCODE_Z -> KeyAction.Run(if (shift) Command.Redo else Command.Undo).takeIf { ctrl }
        KeyEvent.KEYCODE_Y -> KeyAction.Run(Command.Redo).takeIf { ctrl }
        else -> null
    }
}
