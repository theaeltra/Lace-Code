package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostTerminals
import io.github.theaeltra.lacecode.host.TerminalEnd
import io.github.theaeltra.lacecode.host.TerminalEntry
import io.github.theaeltra.lacecode.terminal.SessionEnd
import io.github.theaeltra.lacecode.terminal.TerminalGrid
import io.github.theaeltra.lacecode.terminal.TerminalNotices
import io.github.theaeltra.lacecode.terminal.TerminalSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

internal class FakeGrid : TerminalGrid {
    override var offset = 0L
    var isClosed = false

    override fun attached(start: Long, seen: Long) = false

    override fun feed(output: ByteArray) {
        offset += output.size
    }

    override fun replies() = ByteArray(0)

    override fun notices() = TerminalNotices(null, null)

    override fun release() = -1L

    override fun resize(rows: Int, columns: Int, cellWidth: Int, cellHeight: Int) = Unit

    override fun close() {
        isClosed = true
    }
}

internal class FakeTerminals : HostTerminals {
    val entries = LinkedHashMap<String, TerminalEntry>()
    val typed = HashMap<String, String>()
    val ends = HashMap<String, CompletableDeferred<TerminalEnd>>()
    val offsets = ArrayList<Long>()
    val sizes = ArrayList<String>()
    var failure: String? = null

    fun add(id: String, folder: String, exit: TerminalEnd.Exited? = null) {
        entries[id] = TerminalEntry(id, HostPath(folder), "zsh", HostPath(folder), isBusy = false, exit)
    }

    /** What an agent started. */
    fun addCommand(id: String, command: String, exit: TerminalEnd.Exited? = null) {
        add(id, "/p", exit)
        entries[id] = entries.getValue(id).copy(process = "node", isBusy = exit == null, command = command)
    }

    fun runs(id: String, process: String, isBusy: Boolean) {
        entries[id] = entries.getValue(id).copy(process = process, isBusy = isBusy)
    }

    override suspend fun open(folder: HostPath, rows: Int, columns: Int): String {
        failure?.let { throw HostException(it, it) }
        val id = "new${entries.size}"
        add(id, folder.text)
        return id
    }

    override suspend fun attach(
        id: String,
        offset: Long,
        input: ReceiveChannel<ByteArray>,
        onStart: (start: Long, seen: Long) -> Unit,
        sink: (ByteArray) -> Unit,
    ): TerminalEnd {
        if (id !in entries) throw HostException("not_found", id)
        offsets += offset
        val end = CompletableDeferred<TerminalEnd>()
        ends[id] = end
        onStart(offset, offset)
        sink("$ ".toByteArray())
        return coroutineScope {
            val reader = launch { for (part in input) typed[id] = typed[id].orEmpty() + String(part) }
            try {
                end.await()
            } finally {
                reader.cancel()
            }
        }
    }

    override suspend fun resize(id: String, rows: Int, columns: Int) {
        sizes += "$id $rows $columns"
    }

    override suspend fun close(id: String) {
        entries.remove(id) ?: throw HostException("not_found", id)
    }

    override suspend fun list() = entries.values.toList()
}

class TerminalsTest {
    private val host = FakeTerminals()
    private val notices = Notices()
    private val root = HostPath("/p")
    private val grids = ArrayList<FakeGrid>()

    private fun run(test: suspend (Terminals) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            test(Terminals(scope, host, root, notices, { FakeGrid().also { grids += it } }, {}))
        } finally {
            scope.cancel()
        }
    }

    /** Does what the view does once it is on the screen. */
    private suspend fun attach(session: TerminalSession) {
        val before = host.sizes.size
        session.resize(10, 40, 8, 16)
        until { host.sizes.size > before }
    }

    private suspend fun opened(terminals: Terminals): TerminalSession {
        val before = terminals.sessions.size
        terminals.openNew()
        until { terminals.sessions.size == before + 1 }
        return terminals.active!!.also { attach(it) }
    }

    @Test
    fun showingThePanelOpensOneTerminal() = run { terminals ->
        terminals.show()
        terminals.show()
        until { terminals.sessions.isNotEmpty() }
        terminals.onConnected()
        until { terminals.active?.process == "zsh" }
        assertEquals(1, terminals.sessions.size)
        assertEquals(PanelHeight.Half, terminals.height)
    }

    @Test
    fun aFailureToOpenIsExplainedAndClosesTheEmptyPanel() = run { terminals ->
        host.failure = "disconnected"
        terminals.show()
        until { notices.current != null }
        assertEquals(PanelHeight.Closed, terminals.height)
    }

    @Test
    fun closingAsksOnlyWhileSomethingRuns() = run { terminals ->
        val session = opened(terminals)
        host.runs(session.id, "cargo", isBusy = true)
        terminals.close(session)
        until { terminals.closing != null }
        assertEquals(listOf(session), terminals.sessions.toList())
        terminals.closeNow(session)
        until { host.entries.isEmpty() }
        assertNull(terminals.closing)
        assertTrue(grids.single().isClosed)
        assertEquals(PanelHeight.Closed, terminals.height)
    }

    @Test
    fun runningTerminalsOfTheProjectAreFoundAgain() = run { terminals ->
        host.add("old", "/p")
        host.add("other", "/q")
        host.add("ended", "/p", TerminalEnd.Exited(1, null))
        terminals.onConnected()
        until { terminals.sessions.isNotEmpty() }
        assertEquals(listOf("old"), terminals.sessions.map { it.id })
        assertSame(terminals.sessions.single(), terminals.active)
        assertEquals(PanelHeight.Closed, terminals.height)
    }

    @Test
    fun aNewConnectionContinuesWhereTheOutputStopped() = run { terminals ->
        val session = opened(terminals)
        host.ends.getValue(session.id).completeExceptionally(HostException("disconnected", ""))
        until { host.ends.getValue(session.id).isCompleted }
        terminals.onConnected()
        until { host.offsets.size == 2 }
        assertEquals(listOf(0L, 2L), host.offsets)
        assertNull(session.end)
    }

    @Test
    fun aTerminalTheHostLostStaysVisible() = run { terminals ->
        val session = opened(terminals)
        host.entries.clear()
        terminals.onConnected()
        until { session.end != null }
        assertEquals(SessionEnd.Gone, session.end)
        assertEquals(1, terminals.sessions.size)
    }

    @Test
    fun onlyACleanExitClosesTheTab() = run { terminals ->
        val good = opened(terminals)
        val bad = opened(terminals)
        host.ends.getValue(bad.id).complete(TerminalEnd.Exited(null, 9))
        host.ends.getValue(good.id).complete(TerminalEnd.Exited(0, null))
        until { good !in terminals.sessions && bad.end != null }
        assertEquals(SessionEnd.Exited(null, 9), bad.end)
        assertEquals(listOf(bad), terminals.sessions.toList())
    }

    @Test
    fun theAgentIsStartedOnceAndFoundAgain() = run { terminals ->
        terminals.openAgent("opencode", PanelHeight.Full)
        until { terminals.sessions.isNotEmpty() }
        val session = terminals.active
        assertNotNull(session)
        attach(session!!)
        until { host.typed[session.id] == "opencode\r" }
        assertEquals(PanelHeight.Full, terminals.height)

        val shell = opened(terminals)
        host.runs(session.id, "opencode", isBusy = true)
        assertSame(shell, terminals.active)
        terminals.openAgent("opencode", PanelHeight.Full)
        until { terminals.active === session }
        assertEquals("opencode\r", host.typed[session.id])

        // The user left the agent, so the shell waits in its terminal.
        host.runs(session.id, "zsh", isBusy = false)
        terminals.openAgent("opencode", PanelHeight.Full)
        until { host.typed[session.id] == "opencode\r\u0015opencode\r" }
        assertEquals(2, terminals.sessions.size)
    }

    @Test
    fun theCommandOfAnAgentGetsATabWithoutMovingTheScreen() = run { terminals ->
        val shell = opened(terminals)
        terminals.height = PanelHeight.Closed
        var isRevealed = false
        terminals.onReveal = { isRevealed = true }
        host.addCommand("server", "npm run dev")
        terminals.onAgentTerminals()
        until { terminals.sessions.size == 2 }
        val server = terminals.sessions.last()
        assertEquals("npm run dev", server.name)
        assertSame(shell, terminals.active)
        assertEquals(PanelHeight.Closed, terminals.height)
        until { notices.current != null }
        val notice = notices.current!!
        assertEquals(R.string.agent_started_command, notice.message.id)

        // The same event again, for example after the conversation was opened anew.
        notices.dismiss(notice)
        terminals.onAgentTerminals()
        delay(50)
        assertEquals(2, terminals.sessions.size)
        assertNull(notices.current)

        notice.action!!.run()
        assertSame(server, terminals.active)
        assertEquals(PanelHeight.Half, terminals.height)
        assertTrue(isRevealed)
    }

    @Test
    fun aCommandThatTheAgentStoppedLosesItsTab() = run { terminals ->
        val shell = opened(terminals)
        host.addCommand("server", "npm run dev")
        terminals.onAgentTerminals()
        until { terminals.sessions.size == 2 }
        host.entries -= "server"
        terminals.onAgentTerminals()
        until { terminals.sessions.size == 1 }
        assertEquals(listOf(shell), terminals.sessions.toList())
    }

    @Test
    fun aCommandThatStartsAgainTakesThePlaceOfTheOldOne() = run { terminals ->
        host.addCommand("old", "npm run dev", TerminalEnd.Exited(1, null))
        terminals.onConnected()
        until { terminals.active?.id == "old" }
        terminals.height = PanelHeight.Half
        host.entries -= "old"
        host.addCommand("new", "npm run dev")
        terminals.onAgentTerminals()
        until { terminals.active?.id == "new" }
        assertEquals(listOf("new"), terminals.sessions.map { it.id })
        assertEquals(PanelHeight.Half, terminals.height)
        assertNull(notices.current)
    }

    @Test
    fun anEndedCommandStaysForTheAgentToRead() = run { terminals ->
        host.addCommand("build", "make")
        terminals.onConnected()
        until { terminals.sessions.isNotEmpty() }
        val build = terminals.sessions.single()
        attach(build)
        host.ends.getValue("build").complete(TerminalEnd.Exited(0, null))
        until { build.end != null }
        delay(50)
        assertEquals(listOf(build), terminals.sessions.toList())
        assertTrue("build" in host.entries)
    }

    @Test
    fun aClosedCommandDoesNotComeBack() = run { terminals ->
        host.addCommand("server", "npm run dev")
        terminals.onConnected()
        until { terminals.sessions.isNotEmpty() }
        terminals.onAgentTerminals()
        terminals.closeNow(terminals.sessions.single())
        until { host.entries.isEmpty() }
        delay(50)
        assertTrue(terminals.sessions.isEmpty())
        assertNull(notices.current)
    }

    @Test
    fun linkedPathsAreResolved() {
        val folders = listOf(HostPath("/p/src"), root)
        val home = HostPath("/home")
        fun paths(text: String) = linkedPaths(text, folders, home).map { it.text }
        assertEquals(listOf("/etc/hosts"), paths("/etc/hosts"))
        assertEquals(listOf("/home/a.rs"), paths("~/a.rs"))
        assertEquals(listOf("/p/lib.rs", "/lib.rs"), paths("../lib.rs"))
        assertEquals(listOf("/p/src/a/b.rs", "/p/a/b.rs", "/p/src/b.rs", "/p/b.rs"), paths("a/b.rs"))
        assertEquals(emptyList<HostPath>(), linkedPaths("~/a.rs", folders, home = null))
    }
}
