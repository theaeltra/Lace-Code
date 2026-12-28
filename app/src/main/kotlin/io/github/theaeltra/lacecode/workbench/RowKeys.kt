package io.github.theaeltra.lacecode.workbench

import android.view.KeyEvent
import androidx.annotation.StringRes
import io.github.theaeltra.lacecode.R

/** A key of the row above the soft keyboard. */
internal sealed interface RowKey {
    /** Presses a key. */
    data class Press(val label: String, val keyCode: Int) : RowKey

    /** An arrow, which repeats while it is held. */
    data class Arrow(val icon: Codicon, @StringRes val label: Int, val keyCode: Int) : RowKey

    data object Ctrl : RowKey

    data object Alt : RowKey

    data class Type(val text: String) : RowKey
}

internal const val DEFAULT_ROW_KEYS =
    "Esc Tab Ctrl Alt Left Down Up Right { } ( ) [ ] < > / \\ | = + - _ ; : \" ' ` ! & $ #"

private val Named: Map<String, RowKey> = mapOf(
    "esc" to RowKey.Press("Esc", KeyEvent.KEYCODE_ESCAPE),
    "tab" to RowKey.Press("Tab", KeyEvent.KEYCODE_TAB),
    "home" to RowKey.Press("Home", KeyEvent.KEYCODE_MOVE_HOME),
    "end" to RowKey.Press("End", KeyEvent.KEYCODE_MOVE_END),
    "pageup" to RowKey.Press("PgUp", KeyEvent.KEYCODE_PAGE_UP),
    "pagedown" to RowKey.Press("PgDn", KeyEvent.KEYCODE_PAGE_DOWN),
    "del" to RowKey.Press("Del", KeyEvent.KEYCODE_FORWARD_DEL),
    "ctrl" to RowKey.Ctrl,
    "alt" to RowKey.Alt,
    "left" to RowKey.Arrow(Codicon.ArrowLeft, R.string.key_left, KeyEvent.KEYCODE_DPAD_LEFT),
    "down" to RowKey.Arrow(Codicon.ArrowDown, R.string.key_down, KeyEvent.KEYCODE_DPAD_DOWN),
    "up" to RowKey.Arrow(Codicon.ArrowUp, R.string.key_up, KeyEvent.KEYCODE_DPAD_UP),
    "right" to RowKey.Arrow(Codicon.ArrowRight, R.string.key_right, KeyEvent.KEYCODE_DPAD_RIGHT),
)

private const val MAX_KEYS = 100

/** Keys are separated by spaces. Whatever is not the name of a key is typed as it is. */
internal fun parseRowKeys(text: String): List<RowKey> =
    text.split(' ', '\n', '\t').filter { it.isNotEmpty() }.take(MAX_KEYS)
        .map { Named[it.lowercase()] ?: RowKey.Type(it) }
