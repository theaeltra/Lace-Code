package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.HostPath
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LanguageEditsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val disk = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val files = FakeFiles().also {
        it["/p/a.rs"] = "old one"
        it["/p/b.rs"] = "old two"
    }
    private val notices = Notices()
    private val storage by lazy { AppStorage(folder.root).project(HostPath("/p")) }

    /** The version that the server has, as far as anyone knows. */
    private var told: Long? = null

    @After
    fun stop() = disk.close()

    /** Replaces the first word, with `/p/a.rs` open and `/p/b.rs` closed. */
    private fun change(vararg paths: String) = JSONObject().put(
        "changes",
        JSONObject().also { changes ->
            paths.forEach { changes.put("file://$it", JSONArray(EDIT)) }
        },
    )

    private fun run(test: suspend (LanguageEdits, OpenFile) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val editors = Editors(scope, files, storage, notices, disk) { bytes, _ -> FakeText(bytes) }
        val edits = LanguageEdits(scope, HostPath("/p"), files, editors, notices, { told }) { content, list ->
            FakeText(content).also { it.applyEdits(0, list) }.text.toByteArray()
        }
        try {
            editors.restore(storage.session())
            editors.open(HostPath("/p/a.rs"), keep = true)
            until { editors.active?.text != null }
            test(edits, editors.active!!)
        } finally {
            scope.cancel()
        }
    }

    private val OpenFile.fake get() = text as FakeText

    @Test
    fun openTextsStayUnsavedAndClosedFilesAreWritten() = run { edits, file ->
        assertTrue(edits.apply(change("/p/a.rs", "/p/b.rs")))
        assertEquals("new one", file.fake.text)
        assertTrue(file.isDirty)
        assertEquals("old one", files["/p/a.rs"])
        assertEquals("new two", files["/p/b.rs"])
        assertEquals(R.string.changed_files, notices.current?.message?.id)
        notices.current?.action?.run?.invoke()
        until { files["/p/b.rs"] == "old two" && file.fake.text == "old one" }
    }

    @Test
    fun anOlderTextChangesNothingAnywhere() = run { edits, file ->
        told = file.fake.version
        file.fake.type("!")
        assertFalse(edits.apply(change("/p/a.rs", "/p/b.rs")))
        assertEquals("old one!", file.fake.text)
        assertEquals("old two", files["/p/b.rs"])
        assertEquals(R.string.edit_is_old, notices.current?.message?.id)
    }

    @Test
    fun filesOutsideTheProjectAreRefused() = run { edits, file ->
        files["/other/c.rs"] = "old three"
        assertFalse(edits.apply(change("/p/a.rs", "/other/c.rs")))
        assertEquals("old one", file.fake.text)
        assertEquals("old three", files["/other/c.rs"])
        assertEquals(R.string.edit_outside, notices.current?.message?.id)
    }

    @Test
    fun aFileThatCannotBeWrittenKeepsItsText() = run { edits, file ->
        files.saveFailure = "no_space"
        edits.apply(change("/p/a.rs", "/p/b.rs"))
        assertEquals("new one", file.fake.text)
        assertEquals("old two", files["/p/b.rs"])
        assertEquals(R.string.could_not_save, notices.current?.message?.id)
    }

    private companion object {
        const val EDIT =
            """[{"range": {"start": {"line": 0, "character": 0}, "end": {"line": 0, "character": 3}}, "newText": "new"}]"""
    }
}
