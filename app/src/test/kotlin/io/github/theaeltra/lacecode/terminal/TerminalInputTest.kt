package io.github.theaeltra.lacecode.terminal

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TerminalInputTest {
    @Test
    fun aChangedWordIsRetypedFromTheFirstDifference() {
        assertEquals(0 to "s", retype("l", "ls"))
        assertEquals(2 to "he", retype("teh", "the"))
        assertEquals(3 to "", retype("abc", ""))
        assertEquals(0 to "", retype("same", "same"))
        // One emoji is one character to delete, and it is never cut in half.
        assertEquals(1 to "\uD83D\uDE01", retype("\uD83D\uDE00", "\uD83D\uDE01"))
    }

    @Test
    fun keysHaveTheNumbersOfTheNativeSide() {
        assertEquals(0, terminalKey(KeyEvent.KEYCODE_ENTER)?.ordinal)
        assertEquals(3, terminalKey(KeyEvent.KEYCODE_DEL)?.ordinal)
        assertEquals(13, terminalKey(KeyEvent.KEYCODE_PAGE_DOWN)?.ordinal)
        assertEquals(14, terminalKey(KeyEvent.KEYCODE_F1)?.ordinal)
        assertEquals(25, terminalKey(KeyEvent.KEYCODE_F12)?.ordinal)
        assertNull(terminalKey(KeyEvent.KEYCODE_A))
    }

    @Test
    fun linksAreRead() {
        assertEquals(TerminalLink.Url("http://localhost:3000"), parseLink("url\nhttp://localhost:3000"))
        assertEquals(TerminalLink.File("src/a.rs", 3, 0), parseLink("file\nsrc/a.rs\n3\n0"))
        assertNull(parseLink(""))
    }
}
