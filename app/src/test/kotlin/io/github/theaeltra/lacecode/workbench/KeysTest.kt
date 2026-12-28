package io.github.theaeltra.lacecode.workbench

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeysTest {
    @Test
    fun aSecondQuickTapLocks() {
        assertEquals(Hold.Once, nextHold(Hold.Off, 10))
        assertEquals(Hold.Locked, nextHold(Hold.Once, 200))
        assertEquals(Hold.Off, nextHold(Hold.Once, 2_000))
        assertEquals(Hold.Off, nextHold(Hold.Locked, 100))
    }

    @Test
    fun keysAreReadFromText() {
        assertEquals(
            listOf(
                RowKey.Press("Tab", KeyEvent.KEYCODE_TAB),
                RowKey.Ctrl,
                RowKey.Type("=>"),
                RowKey.Type("{"),
            ),
            parseRowKeys(" tab  Ctrl\n=> { "),
        )
        assertEquals(32, parseRowKeys(DEFAULT_ROW_KEYS).size)
        assertEquals(emptyList<RowKey>(), parseRowKeys(""))
    }

    @Test
    fun aSelectionBecomesALiteralExpression() {
        assertEquals("a\\.b\\(\\\\\\)", escapeRegex("a.b(\\)"))
    }

    @Test
    fun shortcutsMatchExactly() {
        val palette = Shortcut("P", KeyEvent.KEYCODE_P, ctrl = true, shift = true)
        assertEquals("Ctrl+Shift+P", palette.label)
        assertTrue(palette.matches(KeyEvent.KEYCODE_P, ctrl = true, shift = true, alt = false))
        assertFalse(palette.matches(KeyEvent.KEYCODE_P, ctrl = true, shift = false, alt = false))

        val copy = Shortcut("C", KeyEvent.KEYCODE_C, ctrl = true, inEditor = true)
        assertFalse(copy.matches(KeyEvent.KEYCODE_C, ctrl = true, shift = false, alt = false))
    }
}
