package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.editor.Command
import io.github.theaeltra.lacecode.editor.EditorDocument
import io.github.theaeltra.lacecode.editor.EditorView
import io.github.theaeltra.lacecode.editor.KeyAction
import io.github.theaeltra.lacecode.editor.SearchQuery
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Makes [text] match itself in a regular expression. */
internal fun escapeRegex(text: String) = buildString {
    for (character in text) {
        if (character in "\\.+*?()|[]{}^$#&-~") append('\\')
        append(character)
    }
}

/** Find and replace in the visible file. The query stays when another file is shown. */
internal class Find(
    private val scope: CoroutineScope,
    private val notices: Notices,
    private val view: () -> EditorView?,
) {
    var isOpen by mutableStateOf(false)
        private set
    var isReplacing by mutableStateOf(false)

    /** The field should get the focus. The field resets this. */
    var wantsFocus by mutableStateOf(false)
    var text by mutableStateOf(TextFieldValue())
        private set
    var replacement by mutableStateOf(TextFieldValue())
    var query by mutableStateOf(SearchQuery(""))
        private set

    /** What is wrong with the regular expression. */
    var problem by mutableStateOf<String?>(null)
        private set
    var count by mutableIntStateOf(0)
        private set

    /** The selected match, or -1. */
    var index by mutableIntStateOf(-1)
        private set

    private var job: Job? = null

    /** The running search will select a match, so the marks of the last one must not be used. */
    private var willJump = false
    private var marked: EditorDocument? = null
    private var searchedVersion = -1L

    fun open(isReplacing: Boolean) {
        if (view()?.document == null) return
        val selected = selectedText()
        if (selected.isNotEmpty()) {
            query = query.copy(text = if (query.isRegex) escapeRegex(selected) else selected)
        }
        text = TextFieldValue(query.text, TextRange(0, query.text.length))
        this.isReplacing = isReplacing
        isOpen = true
        wantsFocus = true
        search(jump = false)
    }

    /** What a search starts with: a short selection within one line, or nothing. */
    fun selectedText(): String {
        val document = view()?.document ?: return ""
        val isShort = document.selectionEnd - document.selectionStart in 1..MAX_PREFILL
        return if (isShort) document.selectedText().takeIf { '\n' !in it }.orEmpty() else ""
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        wantsFocus = false
        willJump = false
        problem = null
        val previous = job
        job = scope.launch {
            // A search that is still running would mark its matches later.
            previous?.cancelAndJoin()
            marked?.run(Command.ClearMatches)
            marked = null
            view()?.refresh()
        }
        view()?.requestFocus()
    }

    fun onTyped(value: TextFieldValue) {
        text = value
        if (value.text != query.text) change(query.copy(text = value.text))
    }

    fun change(query: SearchQuery) {
        this.query = query
        search(jump = true)
    }

    fun next() = step(Command.FindNext)

    fun previous() = step(Command.FindPrevious)

    private fun step(command: Command) {
        when {
            isOpen -> if (!willJump) view()?.run(KeyAction.Run(command))
            query.text.isEmpty() -> open(isReplacing = false)
            else -> {
                isOpen = true
                search(jump = true)
            }
        }
    }

    fun replace() = edit { document -> document.replace(query, replacement.text) }

    fun replaceAll() = edit { document ->
        notices.show(Message(R.string.replaced_count, document.replaceAll(query, replacement.text)))
    }

    private fun edit(action: (EditorDocument) -> Unit) {
        val view = view() ?: return
        val document = view.document ?: return
        if (willJump || problem != null || query.text.isEmpty()) return
        view.edit(follow = true) { action(document) }
    }

    /** The text or the cursor changed, or another file is shown. */
    fun onChanged() {
        if (!isOpen) return
        val document = view()?.document ?: return
        count = document.matchCount
        index = document.matchIndex
        if (document !== marked || document.version != searchedVersion) search(jump = false, wait = PAUSE_MS)
    }

    private fun search(jump: Boolean, wait: Long = 0) {
        if (jump) willJump = true
        val previous = job
        job = scope.launch {
            previous?.cancelAndJoin()
            delay(wait)
            val view = view() ?: return@launch
            val document = view.document ?: return@launch
            if (document !== marked) marked?.run(Command.ClearMatches)
            marked = document
            val version = document.version
            val found = if (query.text.isEmpty()) null else document.search(query)
            problem = found
            if (query.text.isEmpty() || found != null) document.run(Command.ClearMatches)
            searchedVersion = version
            val jumps = willJump && found == null
            willJump = false
            if (view.document !== document) return@launch
            if (jumps) view.run(KeyAction.Run(Command.FindHere)) else view.refresh()
        }
    }

    private companion object {
        const val PAUSE_MS = 200L
        const val MAX_PREFILL = 200
    }
}
