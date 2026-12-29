package io.github.theaeltra.lacecode.agent

import io.github.theaeltra.lacecode.host.HostPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class VisibleTest {
    private val root = HostPath("/h/p")
    private val home = HostPath("/h")

    private fun warned(path: String? = null, command: String? = null) =
        warnings(listOfNotNull(path), command, root, home)

    @Test
    fun hiddenCharactersAreMarked() {
        assertEquals("a<U+202E>b", visible("a\u202Eb"))
        assertEquals("a<U+200B>b", visibleProse("a\u200Bb"))
        assertEquals("a<U+200D>b", visible("a\u200Db"))
        assertEquals("a\u200Db", visibleProse("a\u200Db"))
        assertEquals("<U+E0041>", visible("\uDB40\uDC41"))
    }

    @Test
    fun ordinaryTextStays() {
        val text = "a\n\tb é 漢"
        assertSame(text, visible(text))
    }

    @Test
    fun pathsAreResolved() {
        assertEquals("/h/a/b", absolute("../a/./b", root, home))
        assertEquals("/h/x", absolute("~/x", root, home))
        assertEquals("/h/p/x", absolute("x", root, home))
    }

    @Test
    fun placesThatMatterAreNamed() {
        assertEquals(emptySet<Warning>(), warned("/h/p/src/a"))
        assertEquals(setOf(Warning.Outside), warned("/h/other"))
        assertEquals(setOf(Warning.Outside), warned("../x"))
        assertEquals(setOf(Warning.GitSettings), warned("/h/p/.git/hooks/pre-commit"))
        assertEquals(setOf(Warning.AgentSettings), warned("/h/p/opencode.json"))
        assertEquals(setOf(Warning.Outside, Warning.TermuxSettings), warned("/h/.termux/x"))
        assertEquals(setOf(Warning.Outside, Warning.ShellStartup), warned(command = "echo x >> ~/.bashrc"))
        assertEquals(emptySet<Warning>(), warned(command = "cargo test > /dev/null"))
    }
}
