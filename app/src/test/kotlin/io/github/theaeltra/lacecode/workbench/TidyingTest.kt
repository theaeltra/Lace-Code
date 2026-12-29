package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.language.RpcFailure
import io.github.theaeltra.lacecode.language.Span
import io.github.theaeltra.lacecode.settings.SettingValues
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TidyingTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val disk = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val files = FakeFiles()
    private val tidiers = FakeTidiers()
    private var settings = SettingValues()

    @After
    fun stop() = disk.close()

    /** Replaces the first letter. */
    private fun edits(text: String) = JSONArray(
        """[{"range": {"start": {"line": 0, "character": 0}, "end": {"line": 0, "character": 1}}, "newText": "$text"}]""",
    )

    private inner class FakeTidiers : Tidiers {
        var all = listOf(Formatter("esbenp.prettier-vscode", "Prettier"))
        var asked = mutableListOf<String>()
        var fails = false
        var whileAsking: () -> Unit = {}
        var fixedPath = "/p/a.rs"
        var last: JSONArray? = null
        lateinit var options: JSONObject

        override fun formatters(file: OpenFile) = all

        override suspend fun format(file: OpenFile, formatter: Formatter, options: JSONObject): JSONArray {
            asked += formatter.id
            this.options = options
            if (fails) throw RpcFailure(1, "broken")
            whileAsking()
            return edits("F")
        }

        override suspend fun fixAll(file: OpenFile, whole: Span): List<Any?> {
            asked += "fix"
            if (fails) throw RpcFailure(1, "broken")
            val changes = JSONObject().put("file://$fixedPath", edits("X"))
            val fix = JSONObject().put("title", "Fix all").put("edit", JSONObject().put("changes", changes))
            return listOf(null, JSONArray().put(fix))
        }

        override suspend fun beforeSave(file: OpenFile) = last
    }

    private fun run(test: suspend (Editors, Tidying, OpenFile) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val storage = AppStorage(folder.root).project(HostPath("/p"))
        val editors = Editors(scope, files, storage, Notices(), disk) { bytes, _ -> FakeText(bytes) }
        val tidying = Tidying(tidiers, { settings }, editors::onReplaced)
        editors.beforeSave = tidying::beforeSave
        try {
            editors.restore(storage.session())
            files["/p/a.rs"] = "abc"
            val path = HostPath("/p/a.rs")
            editors.open(path, keep = true)
            until { editors.active?.text != null }
            test(editors, tidying, editors.active!!)
        } finally {
            scope.cancel()
        }
    }

    private val OpenFile.fake get() = text as FakeText

    private suspend fun Editors.saved(file: OpenFile): String? {
        file.fake.type("!")
        onChanged(file)
        assertTrue(save(file))
        return files["/p/a.rs"]
    }

    private fun set(vararg values: Pair<String, Any>) {
        settings = SettingValues(JSONObject().apply { values.forEach { (key, value) -> put(key, value) } })
    }

    @Test
    fun theFormatterIsTheSetOneOrTheOnlyOne() = run { _, tidying, file ->
        assertEquals("Prettier", tidying.formatterOf(file)?.name)
        tidiers.all += Formatter("clangd", "clangd")
        assertNull(tidying.formatterOf(file))
        set("editor.defaultFormatter" to "Clangd")
        assertEquals("clangd", tidying.formatterOf(file)?.name)
        set("editor.defaultFormatter" to "gone.formatter")
        assertNull(tidying.formatterOf(file))
    }

    @Test
    fun formattingLeavesTextThatChangedMeanwhile() = run { _, tidying, file ->
        assertTrue(tidying.format(file, tidiers.all.first()))
        assertEquals("Fbc", file.fake.text)
        assertTrue(file.isDirty)
        assertTrue(tidiers.options.getBoolean("insertSpaces"))
        tidiers.whileAsking = { file.fake.type("typed") }
        assertFalse(tidying.format(file, tidiers.all.first()))
        assertEquals("Fbctyped", file.fake.text)
    }

    @Test
    fun savingTidiesOnlyWhenTheUserWantsIt() = run { editors, _, file ->
        assertEquals("abc!", editors.saved(file))
        assertEquals(emptyList<String>(), tidiers.asked)
        set("editor.formatOnSave" to true, "lace.fixOnSave" to true)
        assertEquals("Fbc!!", editors.saved(file))
        assertEquals(listOf("fix", "esbenp.prettier-vscode"), tidiers.asked)
        assertFalse(file.isDirty)
        tidiers.last = edits("L")
        assertEquals("Lbc!!!", editors.saved(file))
    }

    @Test
    fun aFixForAnotherFileIsNotUsed() = run { editors, _, file ->
        set("lace.fixOnSave" to true)
        assertEquals("Xbc!", editors.saved(file))
        tidiers.fixedPath = "/p/b.rs"
        file.fake.applyEdits(file.fake.version, edits("a"))
        assertEquals("abc!!", editors.saved(file))
    }

    @Test
    fun brokenToolsDoNotStopSaving() = run { editors, _, file ->
        set("editor.formatOnSave" to true, "lace.fixOnSave" to true)
        tidiers.fails = true
        assertEquals("abc!", editors.saved(file))
    }

    @Test
    fun tabsAreRecognized() {
        assertNull(usesTabs("a\nb"))
        assertEquals(true, usesTabs("a\n\tb\n\tc\n d"))
        assertEquals(false, usesTabs("a\n  b"))
    }
}
