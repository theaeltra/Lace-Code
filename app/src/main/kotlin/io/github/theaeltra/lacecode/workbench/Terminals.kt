package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostTerminals
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.host.TerminalEntry
import io.github.theaeltra.lacecode.terminal.SessionEnd
import io.github.theaeltra.lacecode.terminal.SessionEvents
import io.github.theaeltra.lacecode.terminal.TerminalGrid
import io.github.theaeltra.lacecode.terminal.TerminalSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val DEFAULT_AGENT = "opencode"

internal enum class PanelHeight { Closed, Half, Full }

/** The terminals of one project. The host owns them, so they are found again after a restart. Only for the main thread. */
internal class Terminals(
    private val scope: CoroutineScope,
    private val terminals: HostTerminals,
    private val root: HostPath,
    private val notices: Notices,
    private val newGrid: () -> TerminalGrid,
    private val onCopy: (String) -> Unit,
) : SessionEvents {
    val sessions = mutableStateListOf<TerminalSession>()
    var active by mutableStateOf<TerminalSession?>(null)
        private set
    var height by mutableStateOf(PanelHeight.Closed)

    /** Waits for the user's consent, because something still runs in it. */
    var closing by mutableStateOf<TerminalSession?>(null)

    /** Opening and listing take turns, so that a new terminal is not taken for one from before. */
    private val turns = Mutex()

    /** The command that a terminal was opened for, by its id. */
    private val agents = HashMap<String, String>()

    /** The task that a terminal was opened for, by the id of the terminal. */
    private val tasks = HashMap<String, String>()
    private var refreshing: Job? = null

    fun show() {
        if (height == PanelHeight.Closed) height = PanelHeight.Half
        scope.launch { turns.withLock { if (sessions.isEmpty()) add(null) } }
    }

    fun openNew() {
        if (height == PanelHeight.Closed) height = PanelHeight.Half
        scope.launch { turns.withLock { add(null) } }
    }

    /** Goes to the agent that runs in this project, or starts it. */
    fun openAgent(command: String, wanted: PanelHeight) {
        height = wanted
        scope.launch {
            turns.withLock {
                refresh()
                val alive = sessions.filter { it.end == null }
                val own = alive.filter { agents[it.id] == command }
                val program = command.substringBefore(' ').substringAfterLast('/').take(PROCESS_NAME)
                val running = own.firstOrNull { it.isBusy || it.firstInput != null }
                    ?: alive.firstOrNull { it.process == program }
                val waiting = own.firstOrNull()
                when {
                    running != null -> active = running
                    waiting != null -> {
                        active = waiting
                        waiting.send((CLEAR_LINE + command + "\r").toByteArray())
                    }
                    else -> add(command)
                }
            }
        }
    }

    private suspend fun add(command: String?) {
        val id = try {
            terminals.open(root, ROWS, COLUMNS)
        } catch (error: HostException) {
            if (sessions.isEmpty()) height = PanelHeight.Closed
            notices.show(Message(R.string.could_not_open_terminal, Message.reason(error)))
            return
        }
        val session = TerminalSession(scope, terminals, id, newGrid(), this)
        if (command != null) {
            agents[id] = command
            session.firstInput = HostText.encode(command + "\r")
        }
        sessions += session
        active = session
    }

    /** Opens a terminal that starts with [command]. */
    fun openWith(command: String) {
        if (height == PanelHeight.Closed) height = PanelHeight.Half
        scope.launch { turns.withLock { add(command) } }
    }

    /**
     * Runs [line] in the terminal of the task [key], or in a new one. A task that still runs is only
     * shown, with an offer to start it again.
     */
    fun runTask(name: String, key: String, line: String) {
        if (height == PanelHeight.Closed) height = PanelHeight.Half
        scope.launch {
            turns.withLock {
                refresh()
                val own = sessions.filter { it.end == null && tasks[it.id] == key }
                val running = own.firstOrNull { it.isBusy || it.firstInput != null }
                val idle = own.firstOrNull()
                if (running != null) {
                    active = running
                    val restart = NoticeAction(R.string.restart_task) {
                        closeNow(running)
                        runTask(name, key, line)
                    }
                    notices.show(Message(R.string.task_is_running, name), restart)
                } else if (idle != null) {
                    active = idle
                    agents[idle.id] = line
                    val isElsewhere = idle.directory != null && idle.directory != root
                    val start = if (isElsewhere) "cd -- ${quote(root.text)} && " else ""
                    idle.send(HostText.encode(CLEAR_LINE + start + line + "\r"))
                } else {
                    val before = active
                    add(line)
                    active?.takeIf { it !== before }?.let { tasks[it.id] = key }
                }
            }
        }
    }

    fun activate(session: TerminalSession) {
        active = session
    }

    fun close(session: TerminalSession) {
        scope.launch {
            refresh()
            if (session.isBusy && session.end == null) closing = session else closeNow(session)
        }
    }

    fun closeNow(session: TerminalSession) {
        closing = null
        val index = sessions.indexOf(session)
        if (index < 0) return
        sessions.removeAt(index)
        agents.remove(session.id)
        tasks.remove(session.id)
        if (active === session) active = sessions.getOrNull(index.coerceAtMost(sessions.lastIndex))
        session.detach()
        if (sessions.isEmpty()) height = PanelHeight.Closed
        scope.launch {
            turns.withLock {
                try {
                    terminals.close(session.id)
                } catch (error: HostException) {
                    // It comes back with the next connection.
                    if (error.code != "not_found" && session.end == null) {
                        notices.show(Message(R.string.could_not_close_terminal, Message.reason(error)))
                    }
                }
            }
        }
    }

    /** Replaces an ended terminal by a new one. */
    fun restart(session: TerminalSession) {
        val command = agents[session.id]
        val task = tasks[session.id]
        scope.launch {
            turns.withLock { add(command) }
            if (active === session) return@launch
            if (task != null) active?.let { tasks[it.id] = task }
            closeNow(session)
        }
    }

    fun onConnected() {
        scope.launch {
            turns.withLock {
                val entries = list() ?: return@withLock
                for (session in sessions.toList()) {
                    val entry = entries.firstOrNull { it.id == session.id }
                    if (entry == null) {
                        session.onGone()
                    } else {
                        update(session, entry)
                        session.connect()
                    }
                }
                for (entry in entries) {
                    if (entry.folder != root || entry.exit != null || sessions.any { it.id == entry.id }) continue
                    val session = TerminalSession(scope, terminals, entry.id, newGrid(), this@Terminals, true)
                    update(session, entry)
                    sessions += session
                }
                if (active == null) active = sessions.firstOrNull()
            }
        }
    }

    /** Keeps the names of the running programs current while they are visible. */
    suspend fun watch() {
        while (true) {
            refresh()
            delay(REFRESH_MS)
        }
    }

    private suspend fun refresh() {
        val entries = list() ?: return
        for (entry in entries) sessions.firstOrNull { it.id == entry.id }?.let { update(it, entry) }
    }

    private suspend fun list(): List<TerminalEntry>? =
        try {
            terminals.list()
        } catch (_: HostException) {
            null
        }

    private fun update(session: TerminalSession, entry: TerminalEntry) {
        session.process = entry.process
        session.directory = entry.directory
        session.isBusy = entry.isBusy
    }

    override fun onCopied(text: String) = onCopy(text)

    override fun onEntered() {
        refreshing?.cancel()
        refreshing = scope.launch {
            delay(START_MS)
            refresh()
        }
    }

    /** A terminal that the user left with `exit` goes away by itself. Others stay, so that he sees why. */
    override fun onEnded(session: TerminalSession) {
        if (closing === session) closing = null
        val end = session.end
        if (end is SessionEnd.Exited && end.code == 0) closeNow(session)
    }

    /** The programs run on. */
    fun detachAll() {
        sessions.forEach { it.detach() }
        sessions.clear()
        active = null
    }

    private companion object {
        /** Until the view knows its size. */
        const val ROWS = 24
        const val COLUMNS = 80
        const val REFRESH_MS = 2_000L

        /** A program needs a moment to start. */
        const val START_MS = 300L

        /** Linux cuts the names of processes. */
        const val PROCESS_NAME = 15

        /** Ctrl+U, for text the user left at the prompt. */
        const val CLEAR_LINE = "\u0015"
    }
}

/**
 * Where a path in the output of a program may lead, the most likely place first. [folders] are the places a relative
 * path may start from.
 */
internal fun linkedPaths(text: String, folders: List<HostPath>, home: HostPath?): List<HostPath> {
    if (text.startsWith("/")) return listOf(joined("", text))
    if (text.startsWith("~/")) return listOfNotNull(home?.let { joined(it.text, text.drop(2)) })
    val names = buildList {
        add(text)
        // Git writes a/ and b/ in front of both sides of a diff.
        if (text.startsWith("a/") || text.startsWith("b/")) add(text.drop(2))
    }
    return names.flatMap { name -> folders.map { joined(it.text, name) } }
}

private fun joined(folder: String, path: String): HostPath {
    val parts = ArrayList<String>()
    for (part in "$folder/$path".split('/')) {
        when (part) {
            "", "." -> Unit
            ".." -> parts.removeLastOrNull()
            else -> parts += part
        }
    }
    return HostPath("/" + parts.joinToString("/"))
}
