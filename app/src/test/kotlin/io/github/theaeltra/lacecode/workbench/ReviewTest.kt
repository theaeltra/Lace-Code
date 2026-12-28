package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.editor.DiffChange
import io.github.theaeltra.lacecode.editor.TextDiff
import io.github.theaeltra.lacecode.host.HostPath
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReviewTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val disk = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val files = FakeFiles()
    private val path = HostPath("/p/a.txt")

    @After
    fun stop() = disk.close()

    /** Opens a file with [saved] on disk and [mine] in the editor, and compares them. */
    private fun run(saved: String, mine: String, test: suspend (Editors, DiskReview) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val storage = AppStorage(folder.root).project(HostPath("/p"))
        val editors = Editors(scope, files, storage, Notices(), disk) { bytes, _ -> FakeText(bytes) }
        try {
            files[path.text] = "start"
            editors.restore(storage.session())
            editors.open(path, keep = true)
            until { editors.active?.text != null }
            val file = editors.active!!
            file.text!!.reload(mine.toByteArray(), saved = false)
            editors.onChanged(file)
            files[path.text] = saved
            val review = DiskReview(scope, file, editors) { old, new, _ -> byLine(String(old), String(new)) }
            review.load()
            until { review.diff != null || review.problem != null }
            test(editors, review)
        } finally {
            scope.cancel()
        }
    }

    /** Every line that differs is a change of its own. Both sides need the same number of lines. */
    private fun byLine(old: String, new: String): TextDiff {
        val pairs = old.lines().zip(new.lines())
        val changes = pairs.indices.filter { pairs[it].first != pairs[it].second }
        return TextDiff(changes.map { DiffChange(it, it + 1, it, it + 1) }, emptyList())
    }

    private val DiskReview.mine get() = (file.text as FakeText).text
    private val DiskReview.count get() = diff?.changes?.size

    @Test
    fun takesSingleChangesAndUndoesThem() = run("a\nb\nc", "A\nb\nC") { _, review ->
        assertEquals(2, review.count)
        assertEquals(Conflict.Changed, review.file.conflict)
        review.take(review.diff!!.changes[1])
        assertEquals("A\nb\nc", review.mine)
        until { review.count == 1 }
        assertTrue(review.canUndo)
        review.undo()
        assertEquals("A\nb\nC", review.mine)
        assertFalse(review.canUndo)
        until { review.count == 2 }
        assertEquals("a\nb\nc", files[path.text])
    }

    @Test
    fun takingEverythingEndsTheConflict() = run("a", "A") { _, review ->
        review.take(review.diff!!.changes.single())
        until { review.count == 0 }
        assertNull(review.file.conflict)
        assertFalse(review.file.isDirty)
    }

    @Test
    fun refusesWhenTheTextChangedMeanwhile() = run("a\nb", "A\nb") { editors, review ->
        val change = review.diff!!.changes.single()
        (review.file.text as FakeText).type("!")
        editors.onChanged(review.file)
        review.take(change)
        assertEquals("A\nb!", review.mine)
        assertFalse(review.canUndo)
        until { review.count == 2 }
    }

    @Test
    fun keepMineOverwritesOnlyWhatWasSeen() = run("a", "A") { _, review ->
        files[path.text] = "newer"
        review.keepMine()
        until { review.file.onDisk == versionOf("newer".toByteArray()) }
        assertEquals("newer", files[path.text])
        assertEquals(Conflict.Changed, review.file.conflict)

        review.load()
        until { review.file.conflict != null && review.diff != null }
        Unit
    }

    @Test
    fun keepMineSavesOverTheSeenVersion() = run("a", "A") { _, review ->
        review.keepMine()
        until { files[path.text] == "A" && review.file.conflict == null }
        until { !review.file.isDirty }
    }

    @Test
    fun saysWhyItCannotCompare() = run("a", "A") { _, review ->
        files.failure = "disconnected"
        review.load()
        until { review.problem != null }
        assertEquals(R.string.reason_disconnected, review.problem?.id)
        assertNull(review.diff)
        assertEquals("A", review.mine)

        files.failure = null
        files.content[path.text] = byteArrayOf(0, 1)
        review.load()
        until { review.problem?.id == R.string.disk_is_not_text }
    }
}
