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
}

/** VS Code's default shortcuts. Null for keys that type text or belong to someone else. */
internal fun keyAction(keyCode: Int, ctrl: Boolean, shift: Boolean, alt: Boolean): KeyAction? {
    if (alt) return altAction(keyCode, ctrl, shift)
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
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> KeyAction.Run(
            when {
                !ctrl -> Command.Newline
                shift -> Command.InsertLineAbove
                else -> Command.InsertLineBelow
            },
        )
        KeyEvent.KEYCODE_TAB -> when {
            ctrl -> null
            shift -> KeyAction.Run(Command.Outdent)
            else -> KeyAction.Run(Command.Tab)
        }
        KeyEvent.KEYCODE_ESCAPE -> KeyAction.ClearSelection
        KeyEvent.KEYCODE_A -> KeyAction.Run(Command.SelectAll).takeIf { ctrl }
        KeyEvent.KEYCODE_X -> KeyAction.Cut.takeIf { ctrl }
        KeyEvent.KEYCODE_C -> KeyAction.Copy.takeIf { ctrl }
        KeyEvent.KEYCODE_V -> KeyAction.Paste.takeIf { ctrl }
        KeyEvent.KEYCODE_Z -> KeyAction.Run(if (shift) Command.Redo else Command.Undo).takeIf { ctrl }
        KeyEvent.KEYCODE_Y -> KeyAction.Run(Command.Redo).takeIf { ctrl }
        KeyEvent.KEYCODE_D -> KeyAction.Run(Command.AddNextOccurrence).takeIf { ctrl && !shift }
        KeyEvent.KEYCODE_L -> KeyAction.Run(Command.SelectOccurrences).takeIf { ctrl && shift }
        KeyEvent.KEYCODE_K -> KeyAction.Run(Command.DeleteLines).takeIf { ctrl && shift }
        KeyEvent.KEYCODE_SLASH -> KeyAction.Run(Command.ToggleComment).takeIf { ctrl && !shift }
        KeyEvent.KEYCODE_BACKSLASH -> KeyAction.Run(Command.GoToBracket).takeIf { ctrl && shift }
        KeyEvent.KEYCODE_LEFT_BRACKET ->
            KeyAction.Run(if (shift) Command.Fold else Command.Outdent).takeIf { ctrl }
        KeyEvent.KEYCODE_RIGHT_BRACKET ->
            KeyAction.Run(if (shift) Command.Unfold else Command.Indent).takeIf { ctrl }
        else -> null
    }
}

private fun altAction(keyCode: Int, ctrl: Boolean, shift: Boolean): KeyAction? {
    val isDown = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> false
        KeyEvent.KEYCODE_DPAD_DOWN -> true
        else -> return null
    }
    return KeyAction.Run(
        when {
            ctrl -> if (isDown) Command.AddCursorBelow else Command.AddCursorAbove
            shift -> if (isDown) Command.CopyLinesDown else Command.CopyLinesUp
            else -> if (isDown) Command.MoveLinesDown else Command.MoveLinesUp
        },
    )
}
