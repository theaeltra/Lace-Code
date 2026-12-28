package io.github.theaeltra.lacecode.editor

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class DiffTest {
    @Test
    fun readsTheNumbersFromRust() {
        val data = intArrayOf(
            1,
            1, 2, 1, 2,
            0, 1, 1, -1, 1, 0, 0,
            1, 2, 0, 0, 3, 1, 1, 0, 3, 5, 1, 2,
            2, 0, 2, 0, 2, 0, 0,
        )
        val diff = textDiff("aoldne", data)
        assertEquals(1, diff.changes.single().oldStart)
        assertEquals(2, diff.changes.single().newEnd)
        assertEquals(listOf("a", "old", "ne"), diff.lines.map { it.text })
        assertEquals(listOf(DiffKind.Same, DiffKind.Removed, DiffKind.Added), diff.lines.map { it.kind })
        assertEquals(listOf(2, 0, 0), diff.lines[1].let { listOf(it.oldLine, it.newLine, it.change) })
        assertArrayEquals(intArrayOf(0, 3, 5), diff.lines[1].runs)
        assertArrayEquals(intArrayOf(1, 2), diff.lines[1].marks)
        assertEquals(-1, diff.lines[0].change)
    }

    /** [changes] has the change of each line, or -1. */
    private fun rows(vararg changes: Int, opened: Set<Int> = emptySet()): String {
        val lines = changes.map { DiffLine(DiffKind.Same, 1, 1, it, "", IntArray(0), IntArray(0)) }
        return diffRows(TextDiff(emptyList(), lines), opened).joinToString(" ") {
            when (it) {
                is DiffRow.Change -> "change${it.index}"
                is DiffRow.Line -> "${it.index}"
                is DiffRow.Gap -> "gap${it.start}x${it.count}"
            }
        }
    }

    @Test
    fun leavesOutEqualLinesFarFromChanges() {
        assertEquals("gap0x2 2 3 4 change0 5 6 7 8 gap6x2", rows(-1, -1, -1, -1, -1, 0, -1, -1, -1, -1, -1))
        assertEquals("change0 0 1 2 3 gap1x2 6 7 8 change1 9", rows(0, -1, -1, -1, -1, -1, -1, -1, -1, 1))
    }

    @Test
    fun keepsShortAndOpenedParts() {
        assertEquals("0 1 2 3 change0 4", rows(-1, -1, -1, -1, 0))
        assertEquals("0 1 2 3 4 change0 5", rows(-1, -1, -1, -1, -1, 0, opened = setOf(0)))
        assertEquals("", rows())
    }
}
