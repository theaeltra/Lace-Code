package io.github.theaeltra.lacecode.terminal

/**
 * Implemented in `crates/lace-jni`. Rows and columns are cells, and row 0 is the top of the view. Calls with a closed
 * handle do nothing. Every call may come from any thread.
 */
internal object NativeTerminal {
    init {
        System.loadLibrary("lace_jni")
    }

    /** [palette] has the 16 ANSI colors, then foreground, background, and cursor. */
    external fun open(rows: Int, columns: Int, palette: IntArray): Long

    external fun close(handle: Long)

    external fun setPalette(handle: Long, palette: IntArray)

    /** The output that follows begins at [start]. True when some was lost, and the screen was cleared. */
    external fun attached(handle: Long, start: Long, seen: Long): Boolean

    external fun feed(handle: Long, output: ByteArray)

    /** Answers for the program. Empty when there are none. */
    external fun replies(handle: Long): ByteArray

    /** Puts a new title into [texts] at 0 and copied text at 1. Returns whether the bell rang. */
    external fun notices(handle: Long, texts: Array<String?>): Boolean

    /** Shows an update that was held back for too long. Returns when to call again in ms, or -1. */
    external fun release(handle: Long): Long

    external fun resize(handle: Long, rows: Int, columns: Int, cellWidth: Int, cellHeight: Int)

    /** Fills the fields listed in [TerminalScreen]. */
    external fun state(handle: Long, out: LongArray)

    /** The rows in the format described in [TerminalScreen]. Puts their text into [text]. */
    external fun screen(handle: Long, above: Boolean, showsBlock: Boolean, text: Array<String?>): IntArray

    /** Up into the history when positive. */
    external fun scroll(handle: Long, lines: Int)

    /** 0 scrolls to the end, 1 selects everything, 2 clears the selection. */
    external fun run(handle: Long, command: Int)

    /** [unit]: 0 letter, 1 word, 2 line. */
    external fun select(handle: Long, row: Int, x: Float, unit: Int)

    external fun selectTo(handle: Long, row: Int, x: Float)

    /** The next [selectTo] moves the start or the end of the selection. */
    external fun grab(handle: Long, isStart: Boolean)

    external fun selectedText(handle: Long): String

    /** What to send for a key. [key] is a [TerminalKey] number, [modifiers]: 1 Shift, 2 Alt, 4 Ctrl. */
    external fun key(handle: Long, key: Int, modifiers: Int): ByteArray

    external fun text(handle: Long, text: String, modifiers: Int): ByteArray

    external fun paste(handle: Long, text: String): ByteArray

    /** [action]: 0 press, 1 release, 2 move. [button]: 0 left, 1 middle, 2 right, 3 none. */
    external fun mouse(handle: Long, action: Int, button: Int, row: Int, column: Int, modifiers: Int): ByteArray

    /** Empty when the history should scroll instead. */
    external fun wheel(handle: Long, lines: Int, row: Int, column: Int): ByteArray

    external fun focus(handle: Long, hasFocus: Boolean): ByteArray

    /** Empty, or `url`, or `file`, with the parts on lines of their own. */
    external fun link(handle: Long, row: Int, column: Int): String
}
