package io.github.theaeltra.lacecode.agent

import io.github.theaeltra.lacecode.terminal.TerminalLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinksTest {
    @Test
    fun webAddressesAndFilesAreToldApart() {
        assertEquals(TerminalLink.Url("https://a.b/c#L3"), linkTarget("https://a.b/c#L3"))
        assertEquals(TerminalLink.File("src/a.rs", 0, 0), linkTarget("src/a.rs"))
        assertEquals(TerminalLink.File("a.rs", 12, 0), linkTarget("a.rs:12"))
        assertEquals(TerminalLink.File("a.rs", 12, 5), linkTarget("a.rs:12:5"))
        assertEquals(TerminalLink.File("a.rs", 10, 0), linkTarget("a.rs#L10-L20"))
        assertEquals(TerminalLink.File("/p/a b.rs", 10, 0), linkTarget("file:///p/a%20b.rs#L10"))
    }

    @Test
    fun otherSchemesLeadNowhere() {
        for (address in listOf("javascript:alert(1)", "mailto:a@b.c", "intent://x", "content://x/1", "", "#top")) {
            assertNull(address, linkTarget(address))
        }
    }
}
