package io.github.theaeltra.lacecode.workbench

import android.view.KeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.editor.SuggestionHost
import io.github.theaeltra.lacecode.editor.TypedText
import io.github.theaeltra.lacecode.extension.Snippet
import io.github.theaeltra.lacecode.extension.after
import io.github.theaeltra.lacecode.extension.isWord
import io.github.theaeltra.lacecode.language.RpcFailure
import io.github.theaeltra.lacecode.language.Signature
import io.github.theaeltra.lacecode.language.Span
import io.github.theaeltra.lacecode.language.Suggestion
import io.github.theaeltra.lacecode.language.SuggestionList
import io.github.theaeltra.lacecode.language.isProse
import io.github.theaeltra.lacecode.language.joinsWithDash
import io.github.theaeltra.lacecode.language.keywordsOf
import io.github.theaeltra.lacecode.language.ranked
import io.github.theaeltra.lacecode.language.signatureOf
import io.github.theaeltra.lacecode.language.suggestionOf
import io.github.theaeltra.lacecode.language.suggestionsOf
import io.github.theaeltra.lacecode.language.wordsOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Where the row of the cursor is in the editor view, in pixels. */
internal data class Anchor(val x: Float, val top: Float, val bottom: Float)

/**
 * The list of words, names, and snippets that fit at the cursor, and the
 * parameters of the call around it. Typing never waits for either.
 */
internal class Suggestions(
    private val scope: CoroutineScope,
    private val view: () -> SuggestionHost?,
    private val file: () -> OpenFile?,
    private val servers: () -> LanguageServers?,
    /** The VS Code language id of the file. */
    private val language: () -> String,
    private val snippets: () -> List<Snippet>,
    /** Whether the list comes by itself while typing. */
    private val isAutomatic: () -> Boolean,
    private val variables: (body: String, word: String) -> JSONObject,
) {
    /** Empty while there is nothing to choose. */
    var shown by mutableStateOf<List<Suggestion>>(emptyList())
        private set
    var selected by mutableIntStateOf(0)
        private set
    var signature by mutableStateOf<Signature?>(null)
        private set
    var anchor by mutableStateOf<Anchor?>(null)
        private set

    private var all: SuggestionList? = null

    /** The cursor when [all] was asked for. */
    private var askedAt = 0

    /** Where the word at the cursor begins. */
    private var start = 0
    private var job: Job? = null
    private var signatureJob: Job? = null

    private var lastDocument: TypedText? = null
    private var lastVersion = 0L
    private var lastHead = 0
    private var isAccepting = false

    private fun wordBefore(document: TypedText) = document.textBefore(MAX_WORD).takeLastWhile(::isWord)

    /** After every change of the text or the selection. */
    fun onChanged() {
        val document = view()?.typedText
        val isSame = document === lastDocument
        val isEdit = isSame && document != null && document.version != lastVersion
        val isMoved = document?.head != lastHead
        val isTyped = isEdit && document.head > lastHead
        lastDocument = document
        lastVersion = document?.version ?: 0
        lastHead = document?.head ?: 0
        if (document == null || !isSame || document.hasSelection || document.cursorCount > 1) return hide()
        if (!isEdit) {
            if (isMoved) hide()
            return
        }
        val word = wordBefore(document)
        val last = document.textBefore(1)
        val abilities = file()?.let { servers()?.abilities(it, "completionProvider") }
        val callers = file()?.let { servers()?.abilities(it, "signatureHelpProvider") }?.signatureTriggers.orEmpty()
        if (signature != null || (isTyped && last in callers)) askSignature()
        val isOpen = all != null && document.head - word.length == start && word.isNotEmpty()
        when {
            isAccepting -> close()
            isOpen -> {
                filter(document)
                if (all?.isIncomplete == true) ask(isPaused = true, trigger = null)
            }
            !isTyped || !isAutomatic() -> close()
            last in abilities?.completionTriggers.orEmpty() -> ask(isPaused = false, trigger = last)
            word.isNotEmpty() && !word.first().isDigit() && !isProse(language()) -> ask(isPaused = true, trigger = null)
            else -> close()
        }
    }

    /** Asks for the list even where it does not come by itself. */
    fun trigger() {
        ask(isPaused = false, trigger = null, isWanted = true)
        askSignature()
    }

    private fun ask(isPaused: Boolean, trigger: String?, isWanted: Boolean = false) {
        job?.cancel()
        val document = view()?.typedText ?: return
        val file = file()?.takeIf { it.text === document } ?: return
        val wordStart = document.head - wordBefore(document).length
        if (wordStart != start) {
            all = null
            shown = emptyList()
        }
        start = wordStart
        job = scope.launch {
            if (isPaused) delay(PAUSE_MS)
            val head = document.head
            val answer = async { askServer(document, file, head, trigger) }
            // Words are in the way inside of texts, unless they were asked for.
            val hasOwn = trigger == null && (isWanted || !document.isInQuotes)
            val snippets = if (hasOwn) snippetsAt(document) else emptyList()
            val words = if (hasOwn) wordsAt(document) else emptyList()
            // A quick server fills the list at once, a slow one adds to it later.
            withTimeoutOrNull(SERVER_MS) { answer.join() }
            if (!answer.isCompleted && hasOwn) show(document, SuggestionList(snippets + words, false), head)
            val found = answer.await()
            val others = if (found?.items.isNullOrEmpty()) snippets + words else snippets
            show(document, SuggestionList(found?.items.orEmpty() + others, found?.isIncomplete == true), head)
        }
    }

    private suspend fun askServer(document: TypedText, file: OpenFile, head: Int, trigger: String?): SuggestionList? {
        val servers = servers()?.takeIf { it.abilities(file, "completionProvider") != null } ?: return null
        val point = document.pointOf(head)
        return try {
            val result = servers.ask(file, "textDocument/completion") {
                val context = JSONObject().put("triggerKind", if (trigger != null) 2 else 1)
                put("position", point.json())
                put("context", context.putOpt("triggerCharacter", trigger))
            }
            withContext(Dispatchers.Default) { suggestionsOf(result) }
        } catch (_: RpcFailure) {
            null
        }
    }

    private fun show(document: TypedText, list: SuggestionList, head: Int) {
        val isHere = view()?.typedText === document && document.head - wordBefore(document).length == start
        if (!isHere) return close()
        val chosen = shown.getOrNull(selected)?.takeIf { selected > 0 }
        all = list
        askedAt = head
        filter(document)
        if (chosen != null) selected = shown.indexOfFirst { it.label == chosen.label }.coerceAtLeast(0)
    }

    private fun snippetsAt(document: TypedText): List<Suggestion> {
        val before = document.textBefore(MAX_WORD).dropLastWhile(::isWord)
        return suggestionsOf(snippets().map { it.after(before) }).map { it.at(document) }
    }

    /** What VS Code offers as well when no server helps: keywords, and words of the text. */
    private suspend fun wordsAt(document: TypedText): List<Suggestion> {
        val language = language()
        val word = wordBefore(document)
        val content = document.snapshot()?.bytes?.takeIf { it.size <= MAX_TEXT }
        return withContext(Dispatchers.Default) {
            val keywords = keywordsOf(language)
            val names = keywords.mapTo(HashSet()) { it.label }
            keywords + content?.let { wordsOf(String(it), except = word) }.orEmpty().filter { it.label !in names }
        }.map { it.at(document) }
    }

    /** In CSS a name can have dashes, which end a word elsewhere. */
    private fun Suggestion.at(document: TypedText): Suggestion {
        if (!joinsWithDash(language())) return this
        val length = document.textBefore(MAX_WORD).takeLastWhile { isWord(it) || it == '-' }.length
        return copy(span = Span(document.pointOf(document.head - length), document.pointOf(document.head)))
    }

    private fun filter(document: TypedText) {
        val all = all ?: return
        val word = wordBefore(document)
        val typed = HashMap<Int, String>()
        val found = ranked(all.items) { item ->
            // What an item replaces can begin before the word, such as at a dot or a dash.
            val length = item.span?.let { document.head - document.atPoint(it.start) } ?: word.length
            typed.getOrPut(length) { if (length > 0) document.textBefore(length) else "" }
        }
        // A list that only holds what is already there is in the way.
        val isDone = found.size == 1 && found[0].insert == word && found[0].edits == null
        shown = if (isDone) emptyList() else found
        selected = if (word.isEmpty()) found.indexOfFirst { it.isPreselected }.coerceAtLeast(0) else 0
        place()
    }

    private fun askSignature() {
        signatureJob?.cancel()
        val document = view()?.typedText ?: return
        val file = file()?.takeIf { it.text === document } ?: return
        val servers = servers() ?: return
        if (servers.abilities(file, "signatureHelpProvider") == null) return
        signatureJob = scope.launch {
            val point = document.pointOf(document.head)
            signature = try {
                signatureOf(servers.ask(file, "textDocument/signatureHelp") { put("position", point.json()) })
            } catch (_: RpcFailure) {
                null
            }
            place()
        }
    }

    /** After the text moved below the view. */
    fun place() {
        if (shown.isEmpty() && signature == null) return
        val view = view() ?: return
        val document = view.typedText ?: return
        val top = view.topOf(document.caretRow)
        if (top < -view.rowHeight || top > view.shownHeight) return hide()
        val column = (document.caretColumn - (document.head - start).coerceAtLeast(0)).coerceAtLeast(0)
        anchor = Anchor(view.xOf(column), top, top + view.rowHeight)
    }

    fun close() {
        job?.cancel()
        all = null
        shown = emptyList()
    }

    fun hide() {
        close()
        signatureJob?.cancel()
        signature = null
    }

    /** True when the key was for the list. */
    fun onKey(event: KeyEvent): Boolean {
        val isPlain = !event.isCtrlPressed && !event.isAltPressed && !event.isShiftPressed && !event.isMetaPressed
        if (!isPlain) return false
        if (shown.isEmpty()) {
            if (event.keyCode != KeyEvent.KEYCODE_ESCAPE || signature == null) return false
            hide()
            return true
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN -> selected = (selected + 1) % shown.size
            KeyEvent.KEYCODE_DPAD_UP -> selected = Math.floorMod(selected - 1, shown.size)
            KeyEvent.KEYCODE_ESCAPE -> hide()
            KeyEvent.KEYCODE_TAB -> accept(shown[selected])
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> return onEnter()
            else -> return false
        }
        return true
    }

    /** True when the text of the keyboard was for the list. */
    fun onText(text: String) = text == "\n" && onEnter()

    private fun onEnter(): Boolean {
        val item = shown.getOrNull(selected) ?: return false
        val document = view()?.typedText ?: return false
        if (item.insert == wordBefore(document)) {
            close()
            return false
        }
        accept(item)
        return true
    }

    fun accept(item: Suggestion) {
        val view = view() ?: return
        val document = view.typedText ?: return
        val file = file()?.takeIf { it.text === document } ?: return
        val asked = askedAt
        close()
        val servers = servers()
        val raw = item.raw
        if (raw == null || item.edits != null || servers?.abilities(file, "completionProvider")?.resolvesCompletion != true) {
            return insert(view, document, item, asked)
        }
        // The server may add an import only now.
        val version = document.version
        job = scope.launch {
            val whole = withTimeoutOrNull(RESOLVE_MS) {
                try {
                    (servers.ask(file, "completionItem/resolve", raw) as? JSONObject)?.let { suggestionOf(it) }
                } catch (_: RpcFailure) {
                    null
                }
            }
            if (view.typedText !== document || document.version != version) return@launch
            insert(view, document, item.copy(edits = whole?.edits), asked)
        }
    }

    private fun insert(view: SuggestionHost, document: TypedText, item: Suggestion, asked: Int) {
        val head = document.head
        val word = wordBefore(document)
        val from = item.span?.let { document.atPoint(it.start) } ?: (head - word.length)
        val to = item.span?.let { document.atPoint(it.end) + (head - asked) } ?: head
        val values = if (item.isSnippet) variables(item.insert, word) else JSONObject()
        isAccepting = true
        try {
            view.edit(follow = true) {
                document.complete(minOf(from, head), maxOf(to, head), item.insert, item.isSnippet, item.edits, values)
            }
        } finally {
            isAccepting = false
        }
    }

    private companion object {
        const val PAUSE_MS = 150L
        const val SERVER_MS = 200L
        const val RESOLVE_MS = 1_000L
        const val MAX_WORD = 100
        const val MAX_TEXT = 1024 * 1024
    }
}
