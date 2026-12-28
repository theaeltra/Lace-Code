package io.github.theaeltra.lacecode.editor

import android.os.Build
import android.os.Bundle
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.CompletionInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.SurroundingText
import android.view.inputmethod.TextAttribute
import android.view.inputmethod.TextSnapshot
import androidx.annotation.RequiresApi

/**
 * Connects the keyboard to the document. Nothing here uses the editable of the
 * base class, so every method that would touch it is overridden.
 */
internal class EditorInputConnection(private val view: EditorView, private val document: EditorDocument) :
    BaseInputConnection(view, true) {

    private var batches = 0

    /** A closed connection must not end the word of the one that replaced it. */
    private var closed = false

    /** The keyboard asked to be told about changes under this token. */
    private var monitor: ExtractedTextRequest? = null

    val isBatching get() = batches > 0

    override fun beginBatchEdit(): Boolean {
        if (closed) return false
        batches++
        return true
    }

    override fun endBatchEdit(): Boolean {
        if (batches > 0 && --batches == 0 && !closed) view.reportSelection()
        return batches > 0
    }

    override fun closeConnection() {
        closed = true
        batches = 0
        monitor = null
        super.closeConnection()
    }

    override fun getTextBeforeCursor(length: Int, flags: Int): CharSequence? =
        if (closed) null else document.textBefore(length.coerceIn(0, MAX_TEXT))

    override fun getTextAfterCursor(length: Int, flags: Int): CharSequence? =
        if (closed) null else document.textAfter(length.coerceIn(0, MAX_TEXT))

    override fun getSelectedText(flags: Int): CharSequence? {
        if (closed || !document.hasSelection) return null
        if (document.selectionEnd - document.selectionStart > MAX_TEXT) return null
        return document.selectedText()
    }

    @RequiresApi(Build.VERSION_CODES.S)
    override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int): SurroundingText? {
        if (closed) return null
        val window = TextWindow(document, beforeLength, afterLength) ?: return null
        return SurroundingText(window.text, window.selectionStart, window.selectionEnd, window.offset)
    }

    override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText? {
        if (closed || request == null) return null
        if (flags and InputConnection.GET_EXTRACTED_TEXT_MONITOR != 0) monitor = request
        return extracted()
    }

    /** What to send to a keyboard that monitors the text, with its token. */
    fun monitored(): Pair<Int, ExtractedText>? {
        val request = monitor ?: return null
        return extracted()?.let { request.token to it }
    }

    private fun extracted(): ExtractedText? {
        val window = TextWindow(document, WINDOW, WINDOW) ?: return null
        return ExtractedText().apply {
            text = window.text
            startOffset = window.offset
            partialStartOffset = -1
            partialEndOffset = -1
            selectionStart = window.selectionStart
            selectionEnd = window.selectionEnd
            if (document.hasSelection) this.flags = ExtractedText.FLAG_SELECTING
        }
    }

    /** The one of the base class would describe the unused editable. Without it, input starts over. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun takeSnapshot(): TextSnapshot? = null

    override fun getCursorCapsMode(reqModes: Int) = 0

    override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean =
        intercepted(text) || edit { document.compose(text?.toString().orEmpty(), newCursorPosition) }

    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean =
        intercepted(text) || edit { document.commit(text?.toString().orEmpty(), newCursorPosition) }

    override fun commitCompletion(text: CompletionInfo?) = false

    override fun setComposingRegion(start: Int, end: Int): Boolean =
        edit(follow = false) { document.composeRegion(start, end) }

    override fun finishComposingText(): Boolean =
        edit(follow = false) { document.run(Command.FinishComposing) }

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
        edit { document.deleteSurrounding(beforeLength, afterLength, codePoints = false) }

    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
        edit { document.deleteSurrounding(beforeLength, afterLength, codePoints = true) }

    override fun setSelection(start: Int, end: Int): Boolean {
        if (start < 0 || end < 0) return !closed
        return edit { document.imeSelect(start, end) }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    override fun replaceText(
        start: Int,
        end: Int,
        text: CharSequence,
        newCursorPosition: Int,
        textAttribute: TextAttribute?,
    ): Boolean = edit {
        document.run(Command.FinishComposing)
        document.imeSelect(start, end)
        document.commit(text.toString(), newCursorPosition)
    }

    override fun performContextMenuAction(id: Int): Boolean = !closed && view.runMenuItem(id)

    override fun performPrivateCommand(action: String?, data: Bundle?) = false

    private fun intercepted(text: CharSequence?) =
        !closed && !text.isNullOrEmpty() && view.interceptText?.invoke(text.toString()) == true

    private fun edit(follow: Boolean = true, action: () -> Unit): Boolean {
        if (closed) return false
        view.edit(follow, action)
        return true
    }

    companion object {
        /** The result travels between processes, which limits its size. */
        const val MAX_TEXT = 16_000
        const val WINDOW = 2_000
    }
}

/** Text around the selection. */
internal class TextWindow private constructor(
    val text: String,
    val offset: Int,
    val selectionStart: Int,
    val selectionEnd: Int,
) {
    companion object {
        /** Null when the selection itself is too long to send. */
        operator fun invoke(document: EditorDocument, before: Int, after: Int): TextWindow? {
            val selected = document.selectionEnd - document.selectionStart
            if (selected > EditorInputConnection.MAX_TEXT) return null
            val head = document.textBefore(before.coerceIn(0, EditorInputConnection.MAX_TEXT))
            val tail = document.textAfter(after.coerceIn(0, EditorInputConnection.MAX_TEXT))
            val middle = if (selected > 0) document.selectedText() else ""
            return TextWindow(
                text = head + middle + tail,
                offset = document.selectionStart - head.length,
                selectionStart = head.length,
                selectionEnd = head.length + middle.length,
            )
        }
    }
}
