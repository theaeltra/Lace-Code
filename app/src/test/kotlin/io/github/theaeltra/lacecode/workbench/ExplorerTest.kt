package io.github.theaeltra.lacecode.workbench

import androidx.compose.ui.text.input.TextFieldValue
import io.github.theaeltra.lacecode.host.HostPath
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExplorerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val disk = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val files = FakeFiles()
    private val notices = Notices()
    private val root = HostPath("/p")
    private val src = root.child("src")
    private val a = root.child("a.rs")

    @After
    fun stop() = disk.close()

    private fun run(test: suspend (Explorer, Editors) -> Unit) = runBlocking {
        files.folders += "/p/src"
        files["/p/a.rs"] = "a"
        files["/p/src/b.rs"] = "b"
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val storage = AppStorage(folder.root).project(root)
        val editors = Editors(scope, files, storage, notices, disk) { bytes, _ -> FakeText(bytes) }
        val explorer = Explorer(scope, files, root, editors, notices)
        try {
            editors.restore(Session())
            explorer.onConnected()
            until { explorer.names() == listOf("src", "a.rs") }
            test(explorer, editors)
        } finally {
            scope.cancel()
        }
    }

    private fun Explorer.names() = rows.filterIsInstance<TreeRow.Item>().map { it.name }

    private suspend fun undo() {
        until { notices.current?.action != null }
        val notice = notices.current!!
        notices.dismiss(notice)
        notice.action!!.run()
    }

    @Test
    fun showsAFileThatWasOpenedElsewhere() = run { explorer, _ ->
        explorer.reveal(src.child("b.rs"))
        until { explorer.names() == listOf("src", "b.rs", "a.rs") }
        assertEquals(src.child("b.rs"), explorer.selected)
        assertEquals(src, explorer.targetFolder())
    }

    @Test
    fun createsAndOpensAFile() = run { explorer, editors ->
        explorer.startNew(NameKind.NewFile, src)
        explorer.input!!.text = TextFieldValue("new.rs")
        explorer.submitInput()
        until { editors.active?.path == src.child("new.rs") }
        assertEquals("", files["/p/src/new.rs"])
        assertNull(explorer.input)
    }

    @Test
    fun keepsTheNameFieldAfterAnError() = run { explorer, _ ->
        explorer.startRename(a, isFolder = false)
        explorer.input!!.text = TextFieldValue("z.rs")
        files.failure = "permission_denied"
        explorer.submitInput()
        until { explorer.input?.error != null }
        assertEquals("a", files["/p/a.rs"])
    }

    @Test
    fun renamingAFolderKeepsItsOpenFiles() = run { explorer, editors ->
        val b = src.child("b.rs")
        editors.open(b, keep = true)
        until { editors.active?.text != null }
        val file = editors.active!!
        (file.text as FakeText).type("!")
        editors.onChanged(file)

        explorer.startRename(src, isFolder = true)
        explorer.input!!.text = TextFieldValue("lib")
        explorer.submitInput()
        until { file.path == HostPath("/p/lib/b.rs") }
        assertTrue(editors.save(file))
        assertEquals("b!", files["/p/lib/b.rs"])
        assertNull(files["/p/src/b.rs"])
    }

    @Test
    fun deletingCanBeUndone() = run { explorer, _ ->
        explorer.delete(listOf(a))
        until { files["/p/a.rs"] == null }
        undo()
        until { files["/p/a.rs"] == "a" }
    }

    @Test
    fun movingAsksBeforeReplacingAndCanBeUndone() = run { explorer, _ ->
        files["/p/src/a.rs"] = "old"
        explorer.cut(listOf(a))
        explorer.paste(src)
        until { explorer.question != null }
        assertEquals("old", files["/p/src/a.rs"])
        explorer.question!!.answer.complete(ConflictAnswer(ConflictChoice.Replace))
        until { files["/p/src/a.rs"] == "a" }
        undo()
        until { files["/p/a.rs"] == "a" && files["/p/src/a.rs"] == "old" }
    }

    @Test
    fun cancellingTheQuestionChangesNothing() = run { explorer, _ ->
        files["/p/src/a.rs"] = "old"
        explorer.copy(listOf(a))
        explorer.paste(src)
        until { explorer.question != null }
        explorer.question!!.answer.complete(ConflictAnswer(ConflictChoice.Stop))
        until { explorer.question == null }
        assertEquals("old", files["/p/src/a.rs"])
        assertEquals("a", files["/p/a.rs"])
    }

    @Test
    fun movesSeveralItemsAndUndoesAllOfThem() = run { explorer, _ ->
        files["/p/c.rs"] = "c"
        explorer.startMarking(a)
        explorer.toggleMark(root.child("c.rs"))
        explorer.transfer(explorer.targets(), src, isCopy = false)
        assertNull(explorer.marked)
        until { files["/p/src/a.rs"] == "a" && files["/p/src/c.rs"] == "c" }
        undo()
        until { files["/p/a.rs"] == "a" && files["/p/c.rs"] == "c" }
    }

    @Test
    fun skipsItemsThatAreAlreadyThere() = run { explorer, _ ->
        explorer.transfer(listOf(src.child("b.rs"), a), src, isCopy = false)
        until { files["/p/src/a.rs"] == "a" }
        undo()
        until { files["/p/a.rs"] == "a" }
        assertEquals("b", files["/p/src/b.rs"])
    }

    @Test
    fun offersUndoForWhatWasDoneBeforeAFailure() = run { explorer, _ ->
        explorer.delete(listOf(a, root.child("missing")))
        until { notices.current?.action != null }
        assertNull(files["/p/a.rs"])
        undo()
        until { files["/p/a.rs"] == "a" }
    }

    @Test
    fun stopsMarkingWithTheLastItem() = run { explorer, _ ->
        explorer.toggleMark(a)
        assertNull(explorer.marked)
        explorer.startMarking(a)
        explorer.toggleMark(src)
        explorer.toggleMark(a)
        assertEquals(setOf(src), explorer.marked)
        explorer.toggleMark(src)
        assertNull(explorer.marked)
    }

    @Test
    fun forgetsMarkedItemsThatDisappear() = run { explorer, _ ->
        explorer.startMarking(a)
        files.content.remove("/p/a.rs")
        explorer.refresh()
        until { explorer.marked == null }
    }

    /** Puts two files where an import leaves them. The project already has both names. */
    private suspend fun adoptTwo(explorer: Explorer, answer: ConflictAnswer) {
        files["/p/c.rs"] = "c"
        files["/stage/0/a.rs"] = "new a"
        files["/stage/1/c.rs"] = "new c"
        val adopted = CoroutineScope(currentCoroutineContext()).launch {
            explorer.adopt(listOf(HostPath("/stage/0/a.rs"), HostPath("/stage/1/c.rs")), root, null)
        }
        until { explorer.question != null }
        assertTrue(explorer.question!!.isSeveral)
        explorer.question!!.answer.complete(answer)
        adopted.join()
    }

    @Test
    fun importingCanReplaceEverythingAndBeUndone() = run { explorer, _ ->
        adoptTwo(explorer, ConflictAnswer(ConflictChoice.Replace, forAll = true))
        assertEquals("new a", files["/p/a.rs"])
        assertEquals("new c", files["/p/c.rs"])
        undo()
        until { files["/p/a.rs"] == "a" && files["/p/c.rs"] == "c" }
    }

    @Test
    fun importingCanSkipWhatIsThere() = run { explorer, _ ->
        adoptTwo(explorer, ConflictAnswer(ConflictChoice.Skip, forAll = true))
        assertEquals("a", files["/p/a.rs"])
        assertEquals("c", files["/p/c.rs"])
        assertNull(notices.current)
    }

    @Test
    fun importingCanKeepBoth() = run { explorer, _ ->
        adoptTwo(explorer, ConflictAnswer(ConflictChoice.KeepBoth, forAll = true))
        assertEquals("a", files["/p/a.rs"])
        assertEquals("new a", files["/p/a.rs copy"])
        assertEquals("new c", files["/p/c.rs copy"])
    }

    @Test
    fun knowsWhatIsAFolder() = run { explorer, _ ->
        assertTrue(explorer.isFolder(root))
        assertTrue(explorer.isFolder(src))
        assertFalse(explorer.isFolder(a))
    }

    @Test
    fun movingOutOfTheProjectDoesNotOpenThatFolderHere() = run { explorer, _ ->
        explorer.transfer(listOf(a), HostPath("/other"), isCopy = false)
        until { files["/other/a.rs"] == "a" && notices.current != null }
        assertTrue(explorer.expanded.isEmpty())
    }
}
