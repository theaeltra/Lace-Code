package io.github.theaeltra.lacecode.terminal

import androidx.compose.ui.graphics.toArgb
import io.github.theaeltra.lacecode.theme.WorkbenchColors

/** What a program asked the app to do. [title] is empty when the program took its title back. */
internal class TerminalNotices(val title: String?, val copied: String?)

/** The part of a terminal that takes the output. These calls may come from a worker thread. */
internal interface TerminalGrid : AutoCloseable {
    /** How much output it took so far. */
    val offset: Long

    /** True when output was lost and the screen starts empty. */
    fun attached(start: Long, seen: Long): Boolean

    fun feed(output: ByteArray)

    fun replies(): ByteArray

    fun notices(): TerminalNotices

    fun release(): Long

    fun resize(rows: Int, columns: Int, cellWidth: Int, cellHeight: Int)
}

internal sealed interface TerminalLink {
    data class Url(val url: String) : TerminalLink

    /** [line] and [column] start at 1. 0 means that they were not given. */
    data class File(val path: String, val line: Int, val column: Int) : TerminalLink
}

/** The kind of a cursor, in the order of the native numbers. */
internal enum class CursorShape { Hidden, Block, Underline, Bar }

/** Everything besides [TerminalGrid] is only for the main thread. */
internal class TerminalScreen(palette: IntArray) : TerminalGrid {
    private val handle = NativeTerminal.open(FIRST_ROWS, FIRST_COLUMNS, palette)
    private val state = LongArray(16)
    private val fetched = arrayOfNulls<String>(1)
    private var fetchedVersion = -1L
    private var fetchedAbove = false
    private var fetchedBlock = false

    /**
     * Per row [ROW] numbers: selection from and to in cells (-1 without one), number of runs. Then per run [RUN]
     * numbers: column, width in cells, text start, text length, text color, background or 0, style bits.
     */
    var cells = IntArray(0)
        private set
    var text = ""
        private set

    val version get() = state[0]
    val rows get() = state[2].toInt()
    val columns get() = state[3].toInt()
    val history get() = state[4].toInt()
    val scrolled get() = state[5].toInt()
    val isFullScreen get() = has(1)
    val takesMouse get() = has(2)
    val takesWheel get() = has(4)
    val hasBracketedPaste get() = has(8)
    val cursorBlinks get() = has(16)
    val hasSelection get() = has(32)
    val background get() = state[7].toInt() or OPAQUE
    val cursorRow get() = state[8].toInt()
    val cursorColumn get() = state[9].toInt()
    val cursorWidth get() = state[10].toInt()
    val cursorShape get() = CursorShape.entries[state[11].toInt()]
    val selectionStartRow get() = state[12].toInt()
    val selectionStartColumn get() = state[13].toInt()
    val selectionEndRow get() = state[14].toInt()
    val selectionEndColumn get() = state[15].toInt()

    init {
        refresh()
    }

    private fun has(flag: Int) = state[6].toInt() and flag != 0

    override val offset: Long
        get() = LongArray(state.size).also { NativeTerminal.state(handle, it) }[1]

    override fun attached(start: Long, seen: Long) = NativeTerminal.attached(handle, start, seen)

    override fun feed(output: ByteArray) = NativeTerminal.feed(handle, output)

    override fun replies(): ByteArray = NativeTerminal.replies(handle)

    override fun notices(): TerminalNotices {
        val texts = arrayOfNulls<String>(2)
        NativeTerminal.notices(handle, texts)
        return TerminalNotices(texts[0], texts[1])
    }

    override fun release() = NativeTerminal.release(handle)

    override fun resize(rows: Int, columns: Int, cellWidth: Int, cellHeight: Int) {
        NativeTerminal.resize(handle, rows, columns, cellWidth, cellHeight)
        refresh()
    }

    override fun close() = NativeTerminal.close(handle)

    /** Reads the state again. The output changes it at any time. */
    fun refresh() = NativeTerminal.state(handle, state)

    /** Fetches the rows of the view into [cells] and [text], with one more row on top for [above]. */
    fun fetch(above: Boolean, showsBlock: Boolean) {
        if (version == fetchedVersion && above == fetchedAbove && showsBlock == fetchedBlock) return
        cells = NativeTerminal.screen(handle, above, showsBlock, fetched)
        text = fetched[0].orEmpty()
        fetchedVersion = version
        fetchedAbove = above
        fetchedBlock = showsBlock
    }

    fun setPalette(palette: IntArray) = NativeTerminal.setPalette(handle, palette)

    fun scroll(lines: Int) = change { NativeTerminal.scroll(handle, lines) }

    fun scrollToEnd() = change { NativeTerminal.run(handle, 0) }

    fun selectAll() = change { NativeTerminal.run(handle, 1) }

    fun clearSelection() = change { NativeTerminal.run(handle, 2) }

    fun select(row: Int, x: Float, unit: Int) = change { NativeTerminal.select(handle, row, x, unit) }

    fun selectTo(row: Int, x: Float) = change { NativeTerminal.selectTo(handle, row, x) }

    fun grab(isStart: Boolean) = NativeTerminal.grab(handle, isStart)

    fun selectedText(): String = NativeTerminal.selectedText(handle)

    fun key(key: TerminalKey, modifiers: Int): ByteArray = NativeTerminal.key(handle, key.ordinal, modifiers)

    fun text(text: String, modifiers: Int): ByteArray = NativeTerminal.text(handle, text, modifiers)

    fun paste(text: String): ByteArray = NativeTerminal.paste(handle, text)

    fun mouse(action: Int, button: Int, row: Int, column: Int, modifiers: Int): ByteArray =
        NativeTerminal.mouse(handle, action, button, row, column, modifiers)

    fun wheel(lines: Int, row: Int, column: Int): ByteArray = NativeTerminal.wheel(handle, lines, row, column)

    fun focus(hasFocus: Boolean): ByteArray = NativeTerminal.focus(handle, hasFocus)

    fun link(row: Int, column: Int): TerminalLink? = parseLink(NativeTerminal.link(handle, row, column))

    private inline fun change(action: () -> Unit) {
        action()
        refresh()
    }

    companion object {
        const val ROW = 3
        const val RUN = 7

        const val LETTER = 0
        const val WORD = 1
        const val LINE = 2

        const val PRESS = 0
        const val RELEASE = 1
        const val MOVE = 2

        const val LEFT = 0
        const val MIDDLE = 1
        const val RIGHT = 2

        const val MIN_ROWS = 2
        const val MIN_COLUMNS = 20
        const val FIRST_ROWS = 24
        const val FIRST_COLUMNS = 80

        private const val OPAQUE = 0xFF000000.toInt()
    }
}

internal fun parseLink(link: String): TerminalLink? {
    val parts = link.split('\n')
    return when {
        parts.size >= 2 && parts[0] == "url" -> TerminalLink.Url(parts[1])
        parts.size >= 4 && parts[0] == "file" ->
            TerminalLink.File(parts[1], parts[2].toIntOrNull() ?: 0, parts[3].toIntOrNull() ?: 0)
        else -> null
    }
}

private val PALETTE = listOf(
    "terminal.ansiBlack",
    "terminal.ansiRed",
    "terminal.ansiGreen",
    "terminal.ansiYellow",
    "terminal.ansiBlue",
    "terminal.ansiMagenta",
    "terminal.ansiCyan",
    "terminal.ansiWhite",
    "terminal.ansiBrightBlack",
    "terminal.ansiBrightRed",
    "terminal.ansiBrightGreen",
    "terminal.ansiBrightYellow",
    "terminal.ansiBrightBlue",
    "terminal.ansiBrightMagenta",
    "terminal.ansiBrightCyan",
    "terminal.ansiBrightWhite",
    "terminal.foreground",
    "terminal.background",
    "terminalCursor.foreground",
)

internal fun terminalPalette(colors: WorkbenchColors) = IntArray(PALETTE.size) { colors[PALETTE[it]].toArgb() }
