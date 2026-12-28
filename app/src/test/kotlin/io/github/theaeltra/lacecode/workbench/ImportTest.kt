package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostPath
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ImportTest {
    private class Item(override val name: String, private val text: String?) : ImportItem {
        override val isFolder = false

        override fun children() = emptyList<ImportItem>()

        override fun open() = text?.byteInputStream() ?: throw IOException("gone")
    }

    private class Folder(override val name: String, private vararg val items: ImportItem) : ImportItem {
        override val isFolder = true

        override fun children() = items.toList()

        override fun open() = throw IOException("a folder")
    }

    private val files = FakeFiles()
    private val sent = AtomicLong()

    private fun stage(vararg items: ImportItem) = runBlocking { files.stageItems(files.stage(), items.toList(), sent) }

    @Test
    fun namesCannotLeaveTheFolder() {
        assertEquals(".._.._etc_passwd", importName("../../etc/passwd"))
        assertEquals("file", importName(".."))
        assertEquals("file", importName("  "))
        assertEquals("a_b", importName("a\nb"))
        assertEquals("catatan é.txt", importName(" catatan é.txt "))
    }

    @Test
    fun longNamesKeepTheirEnding() {
        val name = importName("é".repeat(300) + ".kt")
        assertTrue(name.endsWith("é.kt"))
        assertTrue(name.encodeToByteArray().size <= 255)
    }

    @Test
    fun equalNamesGetNumbers() {
        assertEquals(
            listOf("a.txt", "a 3.txt", "a 2.txt", "b"),
            uniqueNames(listOf("a.txt", "a.txt", "a 2.txt", "b")),
        )
    }

    @Test
    fun stagesFilesAndFolders() {
        val staged = stage(
            Item("a.txt", "one"),
            Folder("src", Item("b.txt", "two"), Item("b.txt", "three"), Folder("empty")),
            Item("a.txt", "four"),
        )
        assertEquals(listOf("/stage/0/a.txt", "/stage/1/src", "/stage/2/a.txt"), staged.items.map { it.text })
        assertEquals("one", files["/stage/0/a.txt"])
        assertEquals("two", files["/stage/1/src/b.txt"])
        assertEquals("three", files["/stage/1/src/b 2.txt"])
        assertEquals("four", files["/stage/2/a.txt"])
        assertTrue("/stage/1/src/empty" in files.folders)
        assertEquals(15L, sent.get())
    }

    @Test
    fun leavesOutWhatCannotBeReadCompletely() {
        val staged = stage(Folder("src", Item("good", "1"), Item("bad", null)), Item("a.txt", "2"))
        assertEquals(listOf(HostPath("/stage/1/a.txt")), staged.items)
        assertEquals(listOf("src"), staged.failed)
    }

    @Test
    fun stopsWhenTheStorageIsFull() {
        files.saveFailure = "no_space"
        try {
            stage(Item("a.txt", "1"))
            fail("nothing was thrown")
        } catch (error: HostException) {
            assertEquals("no_space", error.code)
        }
    }
}
