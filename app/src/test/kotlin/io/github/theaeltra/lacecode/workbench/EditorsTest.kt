package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.HostPath
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EditorsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val disk = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val files = FakeFiles()
    private val notices = Notices()
    private val storage by lazy { AppStorage(folder.root).project(HostPath("/p")) }
    private val a = HostPath("/p/a.rs")
    private val b = HostPath("/p/b.rs")

    @After
    fun stop() = disk.close()

    /** Runs [test] as the app would run once, starting with what the last run stored. */
    private fun run(test: suspend (Editors) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val editors = Editors(scope, files, storage, notices, disk) { bytes, _ -> FakeText(bytes) }
        try {
            editors.restore(storage.session())
            test(editors)
        } finally {
            scope.cancel()
        }
    }

    private suspend fun Editors.opened(path: HostPath): OpenFile {
        open(path, keep = true)
        until { active?.path == path && active?.text != null }
        return active!!
    }

    private fun Editors.type(file: OpenFile, text: String) {
        file.fake.type(text)
        onChanged(file)
    }

    private val OpenFile.fake get() = text as FakeText

    @Test
    fun savesWhatWasTyped() = run { editors ->
        files["/p/a.rs"] = "one"
        val file = editors.opened(a)
        editors.type(file, " two")
        assertTrue(file.isDirty)
        assertTrue(editors.save(file))
        assertFalse(file.isDirty)
        assertEquals("one two", files["/p/a.rs"])
        until { storage.backups().isEmpty() }
    }

    @Test
    fun savesEvenWhenTidyingFailsOrHangs() = run { editors ->
        files["/p/a.rs"] = "one"
        val file = editors.opened(a)
        editors.beforeSave = { error("broken") }
        editors.type(file, " two")
        assertTrue(editors.save(file))
        assertEquals("one two", files["/p/a.rs"])

        editors.beforeSave = { awaitCancellation() }
        editors.type(file, " three")
        assertTrue(editors.save(file))
        assertEquals("one two three", files["/p/a.rs"])
        assertFalse(file.isDirty)
    }

    @Test
    fun replacesOnlyUnchangedPreviews() = run { editors ->
        files["/p/a.rs"] = "a"
        files["/p/b.rs"] = "b"
        files["/p/c.rs"] = "c"
        editors.open(a, keep = false)
        until { editors.active?.text != null }
        editors.open(b, keep = false)
        until { editors.active?.text != null }
        assertEquals(listOf(b), editors.open.map { it.path })
        editors.type(editors.active!!, "!")
        editors.open(HostPath("/p/c.rs"), keep = false)
        assertEquals(2, editors.open.size)
        assertEquals("b!", editors.open.first { it.path == b }.fake.text)
    }

    @Test
    fun failedSaveKeepsTheText() = run { editors ->
        files["/p/a.rs"] = "one"
        val file = editors.opened(a)
        editors.type(file, " two")
        files.saveFailure = "no_space"
        assertFalse(editors.save(file))
        assertTrue(file.isDirty)
        assertEquals("one two", file.fake.text)
        assertEquals("one", files["/p/a.rs"])
        assertEquals(R.string.could_not_save, notices.current?.message?.id)
        assertTrue(editors.flushNow())
        assertEquals("one two", String(storage.backup(file.id)!!.content))
    }

    @Test
    fun savesDirectlyOnlyWhenAsked() = run { editors ->
        files["/p/a.rs"] = "one"
        val file = editors.opened(a)
        editors.type(file, "!")
        files.saveFailure = "folder_read_only"
        assertFalse(editors.save(file))
        assertEquals("one", files["/p/a.rs"])
        val action = notices.current?.action
        assertNotNull(action)
        action!!.run()
        until { !file.isDirty }
        assertEquals("one!", files["/p/a.rs"])
    }

    @Test
    fun savingNeverReplacesAnOutsideChange() = run { editors ->
        files["/p/a.rs"] = "one"
        val file = editors.opened(a)
        editors.type(file, " mine")
        files["/p/a.rs"] = "theirs"
        assertFalse(editors.save(file))
        assertEquals(Conflict.Changed, file.conflict)
        assertEquals("theirs", files["/p/a.rs"])

        editors.keepMine(file)
        until { !file.isDirty }
        assertNull(file.conflict)
        assertEquals("one mine", files["/p/a.rs"])
    }

    @Test
    fun keepingMineStopsWhenTheFileChangedAgain() = run { editors ->
        files["/p/a.rs"] = "one"
        val file = editors.opened(a)
        editors.type(file, " mine")
        files["/p/a.rs"] = "theirs"
        assertFalse(editors.save(file))
        files["/p/a.rs"] = "newer"
        val seen = file.onDisk
        editors.keepMine(file)
        until { file.conflict == Conflict.Changed && file.onDisk != null && file.onDisk != seen }
        assertEquals("newer", files["/p/a.rs"])
        assertTrue(file.isDirty)
    }

    @Test
    fun takesTheDiskVersion() = run { editors ->
        files["/p/a.rs"] = "one"
        val file = editors.opened(a)
        editors.type(file, " mine")
        files["/p/a.rs"] = "theirs"
        editors.save(file)
        editors.useDisk(file)
        until { !file.isDirty }
        assertEquals("theirs", file.fake.text)
        assertNull(file.conflict)
    }

    @Test
    fun saveWithALostAnswerIsNoConflict() = run { editors ->
        files["/p/a.rs"] = "one"
        val file = editors.opened(a)
        editors.type(file, " two")
        files.losesAnswer = true
        assertFalse(editors.save(file))
        assertTrue(file.isDirty)
        assertTrue(editors.save(file))
        assertFalse(file.isDirty)
        assertNull(file.conflict)
        assertEquals("one two", files["/p/a.rs"])
        assertEquals(1, files.writes)
    }

    @Test
    fun followsTheDiskOnlyWithoutOwnChanges() = run { editors ->
        files["/p/a.rs"] = "a"
        files["/p/b.rs"] = "b"
        val clean = editors.opened(a)
        val dirty = editors.opened(b)
        editors.type(dirty, " mine")
        files["/p/a.rs"] = "a2"
        files["/p/b.rs"] = "b2"
        editors.check(null)
        until { clean.fake.text == "a2" && dirty.conflict == Conflict.Changed }
        assertFalse(clean.isDirty)
        assertEquals("b mine", dirty.fake.text)
    }

    @Test
    fun keepsTheTextOfADeletedFile() = run { editors ->
        files["/p/a.rs"] = "one"
        val file = editors.opened(a)
        files.content.remove("/p/a.rs")
        editors.check(listOf(a))
        until { file.conflict == Conflict.Deleted }
        assertEquals("one", file.fake.text)
        assertTrue(editors.save(file))
        assertEquals("one", files["/p/a.rs"])
        assertNull(file.conflict)
    }

    @Test
    fun unsavedTextSurvivesARestartWithoutTheHost() {
        run { editors ->
            files["/p/a.rs"] = "one"
            files["/p/b.rs"] = "b"
            editors.opened(b)
            val file = editors.opened(a)
            editors.type(file, " two")
            file.fake.select(3, 5)
            assertTrue(editors.flushNow())
        }
        files.failure = "disconnected"
        run { editors ->
            assertEquals(listOf(b, a), editors.open.map { it.path })
            val file = editors.open.first { it.path == a }
            assertSame(file, editors.active)
            assertEquals("one two", file.fake.text)
            assertEquals(5, file.fake.head)
            assertTrue(file.isDirty)

            files.failure = null
            assertTrue(editors.save(file))
            assertEquals("one two", files["/p/a.rs"])
        }
    }

    @Test
    fun restoredTextStillNoticesAConflict() {
        run { editors ->
            files["/p/a.rs"] = "one"
            val file = editors.opened(a)
            editors.type(file, " two")
            assertTrue(editors.flushNow())
        }
        files["/p/a.rs"] = "changed meanwhile"
        run { editors ->
            val file = editors.open.single()
            assertFalse(editors.save(file))
            assertEquals(Conflict.Changed, file.conflict)
            assertEquals("changed meanwhile", files["/p/a.rs"])
        }
    }

    @Test
    fun backupLeftBehindByAKillAfterSavingIsNoConflict() {
        run { editors ->
            files["/p/a.rs"] = "one"
            val file = editors.opened(a)
            editors.type(file, " two")
            assertTrue(editors.flushNow())
        }
        files["/p/a.rs"] = "one two"
        run { editors ->
            val file = editors.open.single()
            editors.check(null)
            until { !file.isDirty }
            assertNull(file.conflict)
        }
    }

    @Test
    fun backsUpShortlyAfterTyping() = run { editors ->
        files["/p/a.rs"] = "one"
        val file = editors.opened(a)
        editors.type(file, " two")
        until { storage.backups() == setOf(file.id) }
        assertEquals("one two", String(storage.backup(file.id)!!.content))
    }

    @Test
    fun reportsWhenUnsavedTextCannotBeStored() = run { editors ->
        files["/p/a.rs"] = "one"
        val file = editors.opened(a)
        folder.root.deleteRecursively()
        File(folder.root.path).writeText("in the way")
        editors.type(file, " two")
        assertFalse(editors.flushNow())
        assertEquals("one two", file.fake.text)
    }

    @Test
    fun closingAsksForUnsavedText() = run { editors ->
        files["/p/a.rs"] = "one"
        val file = editors.opened(a)
        editors.type(file, " two")
        editors.close(file)
        assertSame(file, editors.closing)
        assertEquals(1, editors.open.size)

        files.saveFailure = "no_space"
        editors.saveAndClose(file)
        until { notices.current != null }
        assertEquals(1, editors.open.size)

        files.saveFailure = null
        editors.saveAndClose(file)
        until { editors.open.isEmpty() }
        assertEquals("one two", files["/p/a.rs"])
    }

    @Test
    fun movingAndDeletingKeepsUnsavedText() = run { editors ->
        files["/p/a.rs"] = "a"
        files["/p/b.rs"] = "b"
        editors.opened(a)
        val dirty = editors.opened(b)
        editors.type(dirty, "!")
        editors.onMoved(b, HostPath("/p/c.rs"))
        assertEquals(HostPath("/p/c.rs"), dirty.path)

        editors.onDeleted(HostPath("/p"))
        assertEquals(listOf(dirty), editors.open.toList())
        assertEquals("b!", dirty.fake.text)
    }

    @Test
    fun remembersTheFilesUsedLast() {
        files["/p/a.rs"] = "a"
        files["/p/b.rs"] = "b"
        run { editors ->
            editors.opened(a)
            editors.opened(b)
            editors.opened(a)
            assertEquals(listOf(a, b), editors.recent)
            editors.onMoved(b, HostPath("/p/c.rs"))
            assertTrue(editors.flushNow())
        }
        run { editors ->
            assertEquals(listOf(a, HostPath("/p/c.rs")), editors.recent)
            editors.onDeleted(a)
            assertEquals(listOf(HostPath("/p/c.rs")), editors.recent)
        }
    }

    @Test
    fun loadsAgainAfterAReconnect() = run { editors ->
        files["/p/a.rs"] = "one"
        files.failure = "disconnected"
        editors.open(a, keep = true)
        until { editors.active?.content is Content.Problem }
        files.failure = null
        editors.onConnected()
        until { editors.active?.text != null }
    }

    @Test
    fun showsBinaryFilesAsAProblem() = run { editors ->
        files.content["/p/a.rs"] = byteArrayOf(1, 0, 2)
        editors.open(a, keep = true)
        until { editors.active?.content is Content.Problem }
    }
}
