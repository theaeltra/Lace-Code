package io.github.theaeltra.lacecode.editor

/**
 * Implemented in `crates/lace-jni`. Positions are UTF-16 offsets, rows and
 * columns are cells of the text grid. Calls with a closed handle do nothing.
 */
internal object NativeEditor {
    init {
        System.loadLibrary("lace_jni")
    }

    /** TextMate scopes, one per line. The style numbers in [rows] count these lines. */
    external fun styles(): String

    /** Returns 0 when the content is not UTF-8. */
    external fun open(content: ByteArray, fileName: String, tab: Int): Long

    external fun close(handle: Long)

    /** The whole text as bytes. [out] gets the state for [markSaved]. For a worker thread. Null once closed. */
    external fun snapshot(handle: Long, out: LongArray): ByteArray?

    /** The text counts as saved whenever it is in this [state] again. -1 fits no state. */
    external fun markSaved(handle: Long, state: Long)

    /** Replaces the text as one undo step. False when [content] is not UTF-8. */
    external fun reload(handle: Long, content: ByteArray, saved: Boolean): Boolean

    /** Empty for plain text. */
    external fun languageName(fileName: String): String

    /**
     * Blocks until there is something to highlight and does one step of it.
     * False once the document is closed or has no highlighting.
     */
    external fun highlight(handle: Long): Boolean

    /** Takes new highlighting, then fills [out] with the fields of `EditorDocument`. */
    external fun state(handle: Long, out: LongArray)

    /** Rows as numbers, see `rows.rs`. Their text goes to the first element of [text]. */
    external fun rows(handle: Long, first: Int, count: Int, fromCell: Int, toCell: Int, text: Array<String?>): IntArray

    external fun wrap(handle: Long, columns: Int)

    external fun hit(handle: Long, row: Int, x: Float): Int

    /** Writes row and column to [out]. */
    external fun locate(handle: Long, position: Int, out: IntArray)

    external fun select(handle: Long, anchor: Int, head: Int)

    external fun selectWord(handle: Long, position: Int)

    external fun selectLine(handle: Long, position: Int)

    /** [motion] is the ordinal of a `Motion`. */
    external fun moveCursor(handle: Long, motion: Int, rows: Int, extend: Boolean)

    external fun delete(handle: Long, motion: Int)

    /** [command] is the ordinal of a `Command`. */
    external fun run(handle: Long, command: Int)

    external fun insert(handle: Long, text: String)

    external fun paste(handle: Long, text: String)

    external fun selectedText(handle: Long): String

    external fun textBefore(handle: Long, length: Int): String

    external fun textAfter(handle: Long, length: Int): String

    external fun compose(handle: Long, text: String, newCursor: Int)

    external fun commit(handle: Long, text: String, newCursor: Int)

    external fun composeRegion(handle: Long, start: Int, end: Int)

    external fun imeSelect(handle: Long, start: Int, end: Int)

    external fun deleteSurrounding(handle: Long, before: Int, after: Int, codePoints: Boolean)

    /** Removes the cursor when there is one already. */
    external fun addCursor(handle: Long, position: Int)

    external fun toggleFold(handle: Long, line: Int)

    /** [detect] = the file's own indentation counts, and [tab] and [spaces] only without one. */
    external fun setOptions(handle: Long, tab: Int, spaces: Boolean, detect: Boolean, autoClose: Boolean)

    /** The position of a line and a column in characters, both counted from 1. */
    external fun positionOf(handle: Long, line: Int, column: Int): Int

    /** Comments and pairs of the language as JSON: `line`, `block`, `pairs`. What is missing stays Lace's own. */
    external fun setSyntax(handle: Long, syntax: String)

    /** Replaces [prefix] characters before the cursor by a snippet. [variables] is a JSON object of texts. */
    external fun insertSnippet(handle: Long, body: String, prefix: Int, variables: String)

    /** The edits since the last call as JSON for a language server, or the whole text. Empty once closed. */
    external fun takeChanges(handle: Long): String

    /** The next [takeChanges] gives the whole text again. */
    external fun forgetChanges(handle: Long)

    /** Whether the text right before the cursor is in a string or a comment. */
    external fun isInQuotes(handle: Long): Boolean

    /** Five numbers each: start line and column, end line and column, kind. False for another version. */
    external fun setProblems(handle: Long, version: Long, problems: IntArray): Boolean

    /** Five numbers each: index in [setProblems], then where it is now. From the top down. */
    external fun problems(handle: Long): IntArray

    /** Edits of a language server as one undo step. False for another version. */
    external fun applyEdits(handle: Long, version: Long, edits: String): Boolean

    /** Puts a suggestion in place of the text from [start] to [end]. */
    external fun complete(
        handle: Long,
        start: Int,
        end: Int,
        text: String,
        isSnippet: Boolean,
        edits: String,
        variables: String,
    )

    /** The line, shifted by 32 bits, and the column of [position]. Both start at 0. */
    external fun pointOf(handle: Long, position: Int): Long

    external fun atPoint(handle: Long, line: Int, character: Int): Int

    /** The definitions in the text, as a JSON array. For a worker thread. */
    external fun symbols(handle: Long): String

    /**
     * Marks what is found, unless the text changes meanwhile. For a worker thread.
     * [options] are the bits of `SearchQuery`. Returns what is wrong with a
     * regular expression, or null.
     */
    external fun search(handle: Long, text: String, options: Int): String?

    /**
     * Marks the lines that differ from [base], unless the text changes meanwhile.
     * Null removes the marks. For a worker thread.
     */
    external fun showChanges(handle: Long, base: ByteArray?)

    /** Replaces the selected match, or all of them. Returns how many when replacing all. */
    external fun replace(handle: Long, text: String, options: Int, replacement: String, all: Boolean): Int

    /** All matches with their lines, as JSON with `version` and `matches`. For a worker thread. */
    external fun listMatches(handle: Long, text: String, options: Int, replacement: String): String

    /** Replaces the matches with these numbers in the list. False when the text has another [version] now. */
    external fun replaceMatches(
        handle: Long,
        text: String,
        options: Int,
        replacement: String,
        version: Long,
        only: IntArray,
    ): Boolean

    /**
     * Compares two versions of a file, for `textDiff`. All text goes to the first
     * place of [text]. Empty when one of them is not UTF-8. For a worker thread.
     */
    external fun diff(old: ByteArray, new: ByteArray, fileName: String, tab: Int, text: Array<String?>): IntArray

    /**
     * Replaces the lines from [first] to before [end] by lines of [source], as one
     * undo step. False when the text has another [version] now.
     */
    external fun takeLines(
        handle: Long,
        version: Long,
        first: Int,
        end: Int,
        source: ByteArray,
        sourceFirst: Int,
        sourceEnd: Int,
    ): Boolean
}

/** The order matches `motion` in `crates/lace-jni/src/editor.rs`. */
internal enum class Motion {
    Left, Right, WordLeft, WordRight, LineStart, LineEnd, Up, Down, DocumentStart, DocumentEnd
}

/** The order matches `run` in `crates/lace-jni/src/editor.rs`. */
internal enum class Command {
    Newline, Tab, Undo, Redo, SelectAll, FinishComposing,
    Outdent, Indent, MoveLinesUp, MoveLinesDown, CopyLinesUp, CopyLinesDown, DeleteLines,
    InsertLineAbove, InsertLineBelow, ToggleComment, GoToBracket,
    AddCursorAbove, AddCursorBelow, AddNextOccurrence, SelectOccurrences, SingleCursor,
    Fold, Unfold, FoldAll, UnfoldAll,
    FindHere, FindNext, FindPrevious, ClearMatches,
}
