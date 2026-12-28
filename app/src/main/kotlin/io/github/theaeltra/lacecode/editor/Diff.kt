package io.github.theaeltra.lacecode.editor

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Lines that differ. They count from 0, and the ends are not included. */
internal class DiffChange(val oldStart: Int, val oldEnd: Int, val newStart: Int, val newEnd: Int)

/** The order matches `crates/lace-editor/src/diff.rs`. */
internal enum class DiffKind { Same, Removed, Added }

/** The line numbers start at 1. 0 means that the line is not in that version. */
internal class DiffLine(
    val kind: DiffKind,
    val oldLine: Int,
    val newLine: Int,
    /** -1 outside of changes. */
    val change: Int,
    val text: String,
    /** Start, length, and style of each colored part. */
    val runs: IntArray,
    /** Start and length of each changed word. */
    val marks: IntArray,
)

/** All lines of two versions of a file in one list. */
internal class TextDiff(val changes: List<DiffChange>, val lines: List<DiffLine>)

/** Reads the numbers of `NativeEditor.diff`. */
internal fun textDiff(text: String, data: IntArray): TextDiff {
    var at = 1
    val changes = List(data[0]) {
        DiffChange(data[at], data[at + 1], data[at + 2], data[at + 3]).also { at += 4 }
    }
    val lines = mutableListOf<DiffLine>()
    var start = 0
    while (at < data.size) {
        val end = start + data[at + 4]
        val runs = at + 7
        val marks = runs + 3 * data[at + 5]
        val next = marks + 2 * data[at + 6]
        lines += DiffLine(
            kind = DiffKind.entries[data[at]],
            oldLine = data[at + 1],
            newLine = data[at + 2],
            change = data[at + 3],
            text = text.substring(start, end),
            runs = data.copyOfRange(runs, marks),
            marks = data.copyOfRange(marks, next),
        )
        start = end
        at = next
    }
    return TextDiff(changes, lines)
}

/** Null when one of the versions is not UTF-8. */
internal suspend fun compareTexts(old: ByteArray, new: ByteArray, fileName: String): TextDiff? =
    withContext(Dispatchers.Default) {
        val text = arrayOfNulls<String>(1)
        val data = NativeEditor.diff(old, new, fileName, TAB, text)
        if (data.isEmpty()) null else textDiff(text[0].orEmpty(), data)
    }

internal sealed interface DiffRow {
    /** Above the lines of a change. */
    data class Change(val index: Int) : DiffRow

    data class Line(val index: Int) : DiffRow

    /** Equal lines that are left out. [start] is the first line of the equal part around them. */
    data class Gap(val start: Int, val count: Int) : DiffRow
}

/** Leaves out equal lines far from any change, except in the parts that start at [opened]. */
internal fun diffRows(diff: TextDiff, opened: Set<Int>): List<DiffRow> = buildList {
    val lines = diff.lines
    var start = 0
    while (start < lines.size) {
        val change = lines[start].change
        var end = start
        while (end < lines.size && lines[end].change == change) end++
        val firstLeftOut = if (start == 0) 0 else start + CONTEXT
        val lastLeftOut = if (end == lines.size) end else end - CONTEXT
        val leftOut = lastLeftOut - firstLeftOut
        if (change >= 0) add(DiffRow.Change(change))
        if (change >= 0 || start in opened || leftOut < 2) {
            for (line in start until end) add(DiffRow.Line(line))
        } else {
            for (line in start until firstLeftOut) add(DiffRow.Line(line))
            add(DiffRow.Gap(start, leftOut))
            for (line in lastLeftOut until end) add(DiffRow.Line(line))
        }
        start = end
    }
}

private const val CONTEXT = 3
private const val TAB = 4
