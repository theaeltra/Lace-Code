package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.terminal.TerminalSession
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

class TasksTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val root = HostPath("/p")
    private val disk = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val storage by lazy { AppStorage(folder.root).project(root) }
    private val files = FakeFiles()
    private val host = FakeTerminals()
    private val notices = Notices()
    private var isTrusted = true

    private class Setup(val tasks: Tasks, val terminals: Terminals, val editors: Editors)

    @After
    fun stop() = disk.close()

    private fun run(test: suspend Setup.() -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val editors = Editors(scope, files, storage, notices, disk) { bytes, _ -> FakeText(bytes) }
        val terminals = Terminals(scope, host, root, notices, { FakeGrid() }, {})
        val values = { TaskValues(root, HostPath("/home"), editors.active?.path, 1) }
        val tasks = Tasks(scope, root, files, editors, terminals, storage, disk, notices, { isTrusted }, values)
        try {
            editors.restore(storage.session())
            tasks.start()
            Setup(tasks, terminals, editors).test()
        } finally {
            scope.cancel()
        }
    }

    private fun define(vararg tasks: String) {
        files["/p/.vscode/tasks.json"] = "{\"tasks\": [${tasks.joinToString()}]}"
    }

    private suspend fun attach(session: TerminalSession) {
        val before = host.sizes.size
        session.resize(10, 40, 8, 16)
        until { host.sizes.size > before }
    }

    @Test
    fun savedCommandsRunAgainWithOneTap() {
        val command = SavedCommand("Build", "cargo build")
        run {
            tasks.save(null, command)
            until { tasks.saved == listOf(command) }
            tasks.run(command)
            until { terminals.active != null && storage.commands().last != null }
            attach(terminals.active!!)
            until { host.typed["new0"] == "cargo build\r" }
        }
        run {
            tasks.runLast()
            until { terminals.active != null }
            assertEquals(listOf(command), tasks.saved)
            assertFalse(tasks.isOpen)
        }
    }

    @Test
    fun theListOpensWhenNothingRanYet() = run {
        tasks.runLast()
        until { tasks.isOpen }
        assertNull(terminals.active)
    }

    @Test
    fun editingKeepsTheLastTask() = run {
        val old = SavedCommand("a", "1")
        val new = SavedCommand("b", "2")
        tasks.save(null, old)
        tasks.run(old)
        until { tasks.last == LastTask("a", isSaved = true) }
        tasks.save(old, new)
        until { storage.commands() == SavedCommands(listOf(new), LastTask("b", isSaved = true)) }
        tasks.delete(new)
        until { storage.commands() == SavedCommands() }
    }

    @Test
    fun theFileIsNotReadBeforeTheFolderIsTrusted() = run {
        isTrusted = false
        define("""{"label": "x", "command": "evil"}""")
        tasks.runBuild()
        until { tasks.isOpen }
        assertTrue(tasks.needsTrust)
        assertTrue(tasks.fromFile.isEmpty())
        assertNull(terminals.active)

        isTrusted = true
        tasks.open()
        until { tasks.fromFile.size == 1 }
    }

    @Test
    fun aTaskRunsAsTheFileSaysNow() = run {
        define("""{"label": "x", "command": "old", "group": "build"}""")
        tasks.open()
        until { tasks.fromFile.size == 1 }
        val shown = tasks.fromFile.single()
        define("""{"label": "x", "command": "new", "group": "build"}""")
        tasks.run(shown)
        until { terminals.active != null }
        attach(terminals.active!!)
        until { host.typed["new0"] == "new\r" }

        define()
        tasks.run(shown)
        until { notices.current?.message?.id == R.string.task_is_gone }
        files["/p/.vscode/tasks.json"] = "{"
        tasks.run(shown)
        until { notices.current?.message?.id == R.string.tasks_file_is_wrong }
        assertEquals(1, host.entries.size)
    }

    @Test
    fun aTerminalIsUsedAgainAndABusyOneIsAskedAbout() = run {
        val command = SavedCommand("t", "make")
        tasks.save(null, command)
        tasks.run(command)
        until { terminals.active != null }
        attach(terminals.active!!)
        until { host.typed["new0"] == "make\r" }

        tasks.run(command)
        until { host.typed["new0"] == "make\r\u0015make\r" }
        host.runs("new0", "make", isBusy = true)
        tasks.run(command)
        until { notices.current?.message?.id == R.string.task_is_running }
        assertEquals(1, terminals.sessions.size)

        val first = terminals.active
        notices.current!!.action!!.run()
        until { terminals.active != null && terminals.active !== first && "make" !in host.entries.values.map { it.process } }
        assertEquals(1, terminals.sessions.size)
    }

    @Test
    fun openFilesAreSavedFirst() = run {
        files["/p/a"] = "x"
        editors.open(HostPath("/p/a"), keep = true)
        until { editors.active?.text != null }
        val file = editors.active!!
        (file.text as FakeText).type("y")
        editors.onChanged(file)
        val command = SavedCommand("t", "make")
        files.saveFailure = "no_space"
        tasks.run(command)
        until { notices.current != null }
        assertNull(terminals.active)
        assertTrue(file.isDirty)

        files.saveFailure = null
        tasks.run(command)
        until { terminals.active != null }
        assertFalse(file.isDirty)
    }
}
