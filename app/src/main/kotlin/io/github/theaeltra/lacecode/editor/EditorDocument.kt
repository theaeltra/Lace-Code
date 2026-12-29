package io.github.theaeltra.lacecode.editor

import io.github.theaeltra.lacecode.language.Point
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Content of a text at one moment. */
internal class Snapshot(val bytes: ByteArray, val state: Long)

/** The part of an open text that matters for its file. Only for the main thread. */
internal interface EditedText : AutoCloseable {
    val isSaved: Boolean

    /** Changes with the text. */
    val version: Long
    val anchor: Int
    val head: Int

    fun select(anchor: Int, head: Int)

    /** Null once closed. */
    suspend fun snapshot(): Snapshot?

    /** The text counts as saved whenever it is in this [state] again. */
    fun markSaved(state: Long)

    fun markUnsaved() = markSaved(-1)

    /** Replaces the text as one undo step. False when [content] is not UTF-8. */
    fun reload(content: ByteArray, saved: Boolean): Boolean

    suspend fun list(query: SearchQuery, replacement: String): TextMatches

    /** Replaces matches of [list] as one undo step. False when the text has changed since [version]. */
    fun replace(query: SearchQuery, replacement: String, version: Long, only: List<Int>): Boolean

    /**
     * Replaces the lines from [first] to before [end] by lines of [source], as one
     * undo step. False when the text has changed since [version].
     */
    fun takeLines(version: Long, first: Int, end: Int, source: ByteArray, sourceFirst: Int, sourceEnd: Int): Boolean

    fun undo()

    /** Marks the lines that differ from [base] unless the text changes meanwhile. Null removes the marks. */
    suspend fun showChanges(base: ByteArray?)

    /**
     * What changed since the last call: `version` with `changes` as the protocol of language
     * servers has them, or with the whole `text`, which comes first. Null once closed.
     */
    fun takeChanges(): JSONObject?

    /** The next [takeChanges] gives the whole text again. */
    fun forgetChanges()

    /** Marks problems, see [NativeEditor.setProblems]. False when the text has changed since [version]. */
    fun showProblems(version: Long, problems: IntArray): Boolean

    /** Where the marked problems are now, see [NativeEditor.problems]. */
    fun problems(): IntArray

    /** Edits of a language server as one undo step. False when the text has changed since [version]. */
    fun applyEdits(version: Long, edits: JSONArray): Boolean
}

/** An open text. Only for the main thread, except [open]. */
internal class EditorDocument private constructor(private val handle: Long) : TypedText {
    private val state = LongArray(24)
    private val place = IntArray(2)
    private val rowText = arrayOfNulls<String>(1)
    private val window = IntArray(4)

    /** Set when the fetched rows no longer show the document. */
    @Volatile
    private var stale = true

    /** Called on the highlighting thread. */
    @Volatile
    var onHighlighted: (() -> Unit)? = null

    var rows = IntArray(0)
        private set
    var text = ""
        private set

    override val version get() = state[0]

    /** Changes when the keyboard has to start over. */
    val epoch get() = state[1]
    override val anchor get() = state[2].toInt()
    override val head get() = state[3].toInt()
    val selectionStart get() = minOf(anchor, head)
    val selectionEnd get() = maxOf(anchor, head)
    override val hasSelection get() = anchor != head

    /** -1 when nothing is being composed. */
    val composingStart get() = state[4].toInt()
    val composingEnd get() = state[5].toInt()
    val rowCount get() = state[6].toInt()
    val width get() = state[7].toInt()
    val lineCount get() = state[8].toInt()
    override val caretRow get() = state[9].toInt()
    override val caretColumn get() = state[10].toInt()
    override val isSaved get() = state[11] != 0L
    val canUndo get() = state[12] != 0L
    val canRedo get() = state[13] != 0L
    val hasWindowsLineEndings get() = state[14] != 0L

    /** Cells of one indentation step. */
    val indentWidth get() = state[15].toInt()
    override val cursorCount get() = state[16].toInt()
    val matchCount get() = state[17].toInt()

    /** The selected match, or -1. */
    val matchIndex get() = state[18].toInt()

    /** Where the main cursor is. Both start at 1, and the column counts characters. */
    val caretLine get() = state[19].toInt()
    val caretCharacter get() = state[20].toInt()

    /** The innermost of the [outline] around the cursor, or -1. */
    val symbolIndex get() = state[21].toInt()

    /** Changes with the symbols of the text. */
    val outlineRevision get() = state[22]

    /** Tab goes to the next stop of a snippet. */
    val isInSnippet get() = state[23] != 0L

    init {
        NativeEditor.state(handle, state)
        thread(name = "lace-highlight", isDaemon = true) {
            while (NativeEditor.highlight(handle)) {
                stale = true
                onHighlighted?.invoke()
            }
        }
    }

    override fun close() {
        onHighlighted = null
        NativeEditor.close(handle)
    }

    override suspend fun snapshot(): Snapshot? = withContext(Dispatchers.Default) {
        val state = LongArray(1)
        NativeEditor.snapshot(handle, state)?.let { Snapshot(it, state[0]) }
    }

    override fun markSaved(state: Long) = change { NativeEditor.markSaved(handle, state) }

    override fun reload(content: ByteArray, saved: Boolean): Boolean {
        var replaced = false
        change { replaced = NativeEditor.reload(handle, content, saved) }
        return replaced
    }

    override suspend fun list(query: SearchQuery, replacement: String) = withContext(Dispatchers.Default) {
        val listed = JSONObject(NativeEditor.listMatches(handle, query.text, query.options, replacement))
        TextMatches(listed.getLong("version"), textMatches(listed.getJSONArray("matches")))
    }

    override fun replace(query: SearchQuery, replacement: String, version: Long, only: List<Int>): Boolean {
        var replaced = false
        change {
            replaced = NativeEditor.replaceMatches(
                handle,
                query.text,
                query.options,
                replacement,
                version,
                only.toIntArray(),
            )
        }
        return replaced
    }

    override fun takeLines(
        version: Long,
        first: Int,
        end: Int,
        source: ByteArray,
        sourceFirst: Int,
        sourceEnd: Int,
    ): Boolean {
        var taken = false
        change { taken = NativeEditor.takeLines(handle, version, first, end, source, sourceFirst, sourceEnd) }
        return taken
    }

    override fun undo() = run(Command.Undo)

    /** Makes [rows] and [text] show this part of the grid. */
    fun fetch(first: Int, count: Int, fromCell: Int, toCell: Int) {
        if (!stale && window[0] == first && window[1] == count && window[2] == fromCell && window[3] == toCell) return
        stale = false
        window[0] = first
        window[1] = count
        window[2] = fromCell
        window[3] = toCell
        NativeEditor.state(handle, state)
        rows = NativeEditor.rows(handle, first, count, fromCell, toCell, rowText)
        text = rowText[0].orEmpty()
    }

    fun positionAt(row: Int, column: Float) = NativeEditor.hit(handle, row, column)

    fun rowOf(position: Int): Int {
        NativeEditor.locate(handle, position, place)
        return place[0]
    }

    /** Only valid right after [rowOf]. */
    val locatedColumn get() = place[1]

    fun wrap(columns: Int) = change { NativeEditor.wrap(handle, columns) }

    override fun select(anchor: Int, head: Int) = change { NativeEditor.select(handle, anchor, head) }

    fun selectWord(position: Int) = change { NativeEditor.selectWord(handle, position) }

    fun selectLine(position: Int) = change { NativeEditor.selectLine(handle, position) }

    fun move(motion: Motion, rows: Int, extend: Boolean) =
        change { NativeEditor.moveCursor(handle, motion.ordinal, rows, extend) }

    fun delete(motion: Motion) = change { NativeEditor.delete(handle, motion.ordinal) }

    fun run(command: Command) = change { NativeEditor.run(handle, command.ordinal) }

    fun insert(text: String) = change { NativeEditor.insert(handle, text) }

    fun paste(text: String) = change { NativeEditor.paste(handle, text) }

    fun selectedText() = NativeEditor.selectedText(handle)

    override fun textBefore(length: Int): String = NativeEditor.textBefore(handle, length)

    override val isInQuotes get() = NativeEditor.isInQuotes(handle)

    fun textAfter(length: Int) = NativeEditor.textAfter(handle, length)

    fun compose(text: String, newCursor: Int) = change { NativeEditor.compose(handle, text, newCursor) }

    fun commit(text: String, newCursor: Int) = change { NativeEditor.commit(handle, text, newCursor) }

    fun composeRegion(start: Int, end: Int) = change { NativeEditor.composeRegion(handle, start, end) }

    fun imeSelect(start: Int, end: Int) = change { NativeEditor.imeSelect(handle, start, end) }

    fun deleteSurrounding(before: Int, after: Int, codePoints: Boolean) =
        change { NativeEditor.deleteSurrounding(handle, before, after, codePoints) }

    fun addCursor(position: Int) = change { NativeEditor.addCursor(handle, position) }

    fun setSyntax(syntax: String) = NativeEditor.setSyntax(handle, syntax)

    fun insertSnippet(body: String, prefix: Int, variables: String) =
        change { NativeEditor.insertSnippet(handle, body, prefix, variables) }

    fun toggleFold(line: Int) = change { NativeEditor.toggleFold(handle, line) }

    override fun takeChanges(): JSONObject? =
        NativeEditor.takeChanges(handle).takeIf { it.isNotEmpty() }?.let(::JSONObject)

    override fun forgetChanges() = NativeEditor.forgetChanges(handle)

    override fun showProblems(version: Long, problems: IntArray): Boolean {
        var shown = false
        change { shown = NativeEditor.setProblems(handle, version, problems) }
        return shown
    }

    override fun problems(): IntArray = NativeEditor.problems(handle)

    override fun applyEdits(version: Long, edits: JSONArray): Boolean {
        var applied = false
        change { applied = NativeEditor.applyEdits(handle, version, edits.toString()) }
        return applied
    }

    /** Puts a suggestion in place of the text from [start] to [end], with [edits] elsewhere, as one undo step. */
    override fun complete(
        start: Int,
        end: Int,
        text: String,
        isSnippet: Boolean,
        edits: JSONArray?,
        variables: JSONObject,
    ) =
        change {
            val more = (edits ?: JSONArray()).toString()
            NativeEditor.complete(handle, start, end, text, isSnippet, more, variables.toString())
        }

    override fun pointOf(position: Int): Point {
        val point = NativeEditor.pointOf(handle, position)
        return Point((point shr 32).toInt(), point.toInt())
    }

    override fun atPoint(point: Point) = NativeEditor.atPoint(handle, point.line, point.character)

    fun setOptions(options: EditorOptions) = change {
        NativeEditor.setOptions(handle, options.tab, options.spaces, options.detect, options.autoClose)
    }

    /** The position of a line and a column in characters, both counted from 1. */
    fun positionOf(line: Int, column: Int): Int = NativeEditor.positionOf(handle, line, column)

    /** Takes over what the highlighting thread has found. */
    fun sync() = NativeEditor.state(handle, state)

    suspend fun outline(): Outline {
        val symbols = withContext(Dispatchers.Default) { codeSymbols(JSONArray(NativeEditor.symbols(handle))) }
        sync()
        return Outline(symbols, symbolIndex)
    }

    override suspend fun showChanges(base: ByteArray?) {
        withContext(Dispatchers.Default) { NativeEditor.showChanges(handle, base) }
        change {}
    }

    /** Marks what is found. Returns what is wrong with a regular expression, or null. */
    suspend fun search(query: SearchQuery): String? {
        val problem = withContext(Dispatchers.Default) { NativeEditor.search(handle, query.text, query.options) }
        change {}
        return problem
    }

    /** Replaces the selected match and selects the next one. */
    fun replace(query: SearchQuery, replacement: String) =
        change { NativeEditor.replace(handle, query.text, query.options, replacement, all = false) }

    /** Returns how many there were. */
    fun replaceAll(query: SearchQuery, replacement: String): Int {
        var count = 0
        change { count = NativeEditor.replace(handle, query.text, query.options, replacement, all = true) }
        return count
    }

    private inline fun change(action: () -> Unit) {
        action()
        NativeEditor.state(handle, state)
        stale = true
    }

    companion object {
        /** Null when the content is not UTF-8. Takes time for large files. */
        fun open(content: ByteArray, fileName: String, tab: Int = 4): EditorDocument? =
            NativeEditor.open(content, fileName, tab).takeIf { it != 0L }?.let(::EditorDocument)

        /** Null for plain text. */
        fun languageName(fileName: String): String? = NativeEditor.languageName(fileName).ifEmpty { null }
    }
}
