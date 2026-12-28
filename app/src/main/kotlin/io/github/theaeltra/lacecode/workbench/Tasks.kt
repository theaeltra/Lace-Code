package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostFiles
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostText
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A command the user wrote for this project. */
internal data class SavedCommand(val name: String, val command: String)

/** The task that the Run button starts. */
internal data class LastTask(val name: String, val isSaved: Boolean)

internal data class SavedCommands(val commands: List<SavedCommand> = emptyList(), val last: LastTask? = null)

/**
 * The commands of a project that run with one tap: those the user saved, and those of
 * `.vscode/tasks.json`. The file belongs to the project, so it is only read in a trusted folder.
 */
internal class Tasks(
    private val scope: CoroutineScope,
    private val root: HostPath,
    private val files: HostFiles,
    private val editors: Editors,
    private val terminals: Terminals,
    private val storage: ProjectStorage,
    private val disk: CoroutineContext,
    private val notices: Notices,
    private val isTrusted: () -> Boolean,
    private val values: () -> TaskValues,
) {
    var saved by mutableStateOf(emptyList<SavedCommand>())
        private set
    var fromFile by mutableStateOf(emptyList<TaskSpec>())
        private set
    var last by mutableStateOf<LastTask?>(null)
        private set

    /** What is wrong with the file. */
    var problem by mutableStateOf<Message?>(null)
        private set

    /** Whether the list is shown. */
    var isOpen by mutableStateOf(false)

    val needsTrust get() = !isTrusted()

    private var starting: Job? = null

    fun start() {
        starting = scope.launch {
            val stored = withContext(disk) { storage.commands() }
            saved = stored.commands
            last = stored.last
        }
    }

    fun open() {
        isOpen = true
        scope.launch { read() }
    }

    /** Runs the last task again, or shows the list when there is none. */
    fun runLast() {
        val values = values()
        scope.launch {
            starting?.join()
            val last = last
            val command = saved.firstOrNull { it.name == last?.name }
            when {
                last == null -> open()
                last.isSaved -> if (command == null) open() else runSaved(command)
                needsTrust -> open()
                else -> runFromFile(last.name, values)
            }
        }
    }

    fun runBuild() {
        val values = values()
        scope.launch {
            read()
            val builds = fromFile.filter { it.isBuild }
            val task = builds.firstOrNull { it.isDefault } ?: builds.singleOrNull()
            if (task == null) isOpen = true else runFromFile(task.label, values)
        }
    }

    fun run(command: SavedCommand) {
        scope.launch { runSaved(command) }
    }

    fun run(task: TaskSpec) {
        val values = values()
        scope.launch { runFromFile(task.label, values) }
    }

    /** Stores [command] in the place of [old], or as a new one. */
    fun save(old: SavedCommand?, command: SavedCommand) = change {
        val others = saved.filter { it == old || it.name != command.name }
        saved = if (old in others) others.map { if (it == old) command else it } else others + command
        if (old != null && last == LastTask(old.name, isSaved = true)) last = LastTask(command.name, isSaved = true)
    }

    fun delete(command: SavedCommand) = change {
        saved = saved - command
        if (last == LastTask(command.name, isSaved = true)) last = null
    }

    private suspend fun runSaved(command: SavedCommand) {
        if (!saveOpenFiles()) return
        terminals.runTask(command.name, "saved:${command.name}", command.command)
        change { last = LastTask(command.name, isSaved = true) }
    }

    private suspend fun runFromFile(label: String, values: TaskValues) {
        if (!saveOpenFiles()) return
        // The file may have changed since it was shown.
        read()
        val wrong = problem
        val task = fromFile.firstOrNull { it.label == label }
        try {
            if (wrong != null) throw TaskProblem(wrong)
            if (task == null) throw TaskProblem(Message(R.string.task_is_gone, label))
            terminals.runTask(label, "file:$label", commandLine(task, values))
            change { last = LastTask(label, isSaved = false) }
        } catch (problem: TaskProblem) {
            notices.show(problem.shown)
        }
    }

    private suspend fun saveOpenFiles(): Boolean =
        editors.open.filter { it.isDirty }.all { editors.save(it) }

    private suspend fun read() {
        var found = emptyList<TaskSpec>()
        var wrong: Message? = null
        if (isTrusted()) {
            try {
                val content = files.read(root.child(".vscode").child("tasks.json"), MAX_SIZE)
                found = withContext(Dispatchers.Default) { readTasks(HostText.decode(content.bytes)) }
            } catch (error: HostException) {
                if (error.code != "not_found" && error.code != "not_a_directory") wrong = Message.reason(error)
            } catch (error: TaskProblem) {
                wrong = error.shown
            }
        }
        fromFile = found
        problem = wrong
    }

    private fun change(action: () -> Unit) {
        scope.launch {
            starting?.join()
            action()
            val current = SavedCommands(saved, last)
            withContext(disk) {
                try {
                    storage.saveCommands(current)
                } catch (_: IOException) {
                    // The commands stay usable until the app is closed.
                }
            }
        }
    }

    private companion object {
        const val MAX_SIZE = 1024L * 1024
    }
}
