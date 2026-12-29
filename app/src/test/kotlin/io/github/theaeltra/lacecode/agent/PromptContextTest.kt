package io.github.theaeltra.lacecode.agent

import io.github.theaeltra.lacecode.host.HostPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PromptContextTest {
    @Test
    fun filesAreLinkedByTheirAddress() {
        assertEquals("file:///p/a%20b%23.rs", fileUri(HostPath("/p/a b#.rs")))
        assertEquals("file:///p/%C3%A9%FF", fileUri(HostPath("/p/é\uDCFF")))
        val block = promptOf("look", listOf(FileContext(HostPath("/p/a.rs"))), takesFiles = false).getJSONObject(1)
        assertEquals("resource_link", block.getString("type"))
        assertEquals("file:///p/a.rs", block.getString("uri"))
        assertEquals("a.rs", block.getString("name"))
    }

    @Test
    fun textIsEmbeddedWhenTheAgentTakesIt() {
        val context = listOf(TextContext("a.rs:1-2", "file:///p/a.rs#L1-L2", "one\ntwo"))
        val prompt = promptOf("look", context, takesFiles = true)
        assertEquals("look", prompt.getJSONObject(0).getString("text"))
        val resource = prompt.getJSONObject(1).getJSONObject("resource")
        assertEquals("one\ntwo", resource.getString("text"))
        assertEquals("file:///p/a.rs#L1-L2", resource.getString("uri"))
    }

    @Test
    fun attachedTextCannotEndItsOwnBlock() {
        val context = listOf(TextContext("Output", "terminal:///output", "a\n````\nb\n"))
        val block = promptOf("look", context, takesFiles = false).getJSONObject(1)
        assertEquals("text", block.getString("type"))
        assertEquals("\nOutput:\n`````\na\n````\nb\n`````", block.getString("text"))
    }

    @Test
    fun aMentionIsTheWordAtTheCursor() {
        assertEquals(Mention(0, ""), mentionAt("@", 1))
        assertEquals(Mention(5, "src/ma"), mentionAt("read @src/main", 12))
        assertNull(mentionAt("mail me@home", 12))
        assertNull(mentionAt("@a b", 4))
        assertNull(mentionAt("@a", 0))
        assertNull(mentionAt("", 0))
    }
}
