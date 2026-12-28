package io.github.theaeltra.lacecode.terminal

import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection

/**
 * Takes text from the soft keyboard. A terminal has no text to give back. A word that is still being composed is
 * typed at once, and corrected with Backspace when it changes.
 */
internal class TerminalInput(private val view: TerminalView) : BaseInputConnection(view, false) {
    private var composed = ""

    override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
        val word = text?.toString().orEmpty()
        composed = if (replace(word)) word else ""
        return true
    }

    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
        replace(text?.toString().orEmpty())
        composed = ""
        return true
    }

    override fun finishComposingText(): Boolean {
        composed = ""
        return true
    }

    override fun setComposingRegion(start: Int, end: Int) = true

    override fun setSelection(start: Int, end: Int) = true

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
        composed = ""
        view.typeKey(TerminalKey.Backspace, minOf(beforeLength, MOST_KEYS))
        view.typeKey(TerminalKey.Delete, minOf(afterLength, MOST_KEYS))
        return true
    }

    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int) =
        deleteSurroundingText(beforeLength, afterLength)

    override fun performEditorAction(actionCode: Int): Boolean {
        composed = ""
        view.typeKey(TerminalKey.Enter, 1)
        return true
    }

    override fun sendKeyEvent(event: KeyEvent): Boolean {
        composed = ""
        return super.sendKeyEvent(event)
    }

    /** False when the text became a key press because of a modifier held in the key row. */
    private fun replace(word: String): Boolean {
        val (deleted, typed) = retype(composed, word)
        if (deleted == 0 && typed.isNotEmpty() && view.interceptText?.invoke(typed) == true) return false
        view.typeKey(TerminalKey.Backspace, deleted)
        if (typed.isNotEmpty()) view.typeText(typed)
        return true
    }

    private companion object {
        const val MOST_KEYS = 1000
    }
}
