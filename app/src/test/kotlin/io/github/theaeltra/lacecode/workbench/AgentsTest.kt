package io.github.theaeltra.lacecode.workbench

import androidx.compose.ui.text.input.TextFieldValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.AgentState
import io.github.theaeltra.lacecode.agent.FileContext
import io.github.theaeltra.lacecode.agent.ImageContext
import io.github.theaeltra.lacecode.agent.Permission
import io.github.theaeltra.lacecode.agent.PermissionOption
import io.github.theaeltra.lacecode.agent.SignIn
import io.github.theaeltra.lacecode.host.AgentEnd
import io.github.theaeltra.lacecode.host.AgentEntry
import io.github.theaeltra.lacecode.host.HostAgents
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostPath
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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

/** Keeps the events of each session, as the host does. */
private class FakeAgents : HostAgents {
    val entries = mutableListOf<AgentEntry>()
    val events = HashMap<String, MutableList<JSONObject>>()
    val calls = mutableListOf<String>()
    val prompts = mutableListOf<String>()
    var lastPrompt: JSONArray? = null
    val attached = mutableListOf<Long>()
    var failure: HostException? = null
    var promptFailure: HostException? = null

    /** Ends the attachments once. */
    var end: AgentEnd? = null
    var isConnected = true

    fun add(id: String, vararg states: String) {
        entries += AgentEntry(id, HostPath("/p"), listOf("agent"), null, "stopped", false, 0, 0)
        for (state in states) event(id, """{"kind": "state", "state": "$state"}""")
    }

    fun event(id: String, json: String) {
        val events = events.getOrPut(id, ::mutableListOf)
        events += JSONObject(json).put("n", events.size + 1).put("at", 0)
    }

    private fun check() {
        if (!isConnected) throw HostException("disconnected", "")
        failure?.let { throw it }
    }

    override suspend fun open(folder: HostPath, command: List<String>): String {
        check()
        calls += "open $command"
        val id = "new${entries.size}"
        add(id, "starting")
        return id
    }

    override suspend fun resume(id: String) {
        check()
        calls += "resume $id"
        event(id, """{"kind": "state", "state": "starting"}""")
        event(id, """{"kind": "state", "state": "ready"}""")
    }

    override suspend fun authenticate(id: String, method: String) {
        calls += "authenticate $method"
    }

    override suspend fun attach(id: String, after: Long, onEvent: (JSONObject) -> Unit): AgentEnd {
        check()
        attached += after
        var sent = after.toInt()
        while (true) {
            if (!isConnected) throw HostException("disconnected", "")
            val events = events[id] ?: throw HostException("not_found", "")
            while (sent < events.size) onEvent(events[sent++])
            end?.let {
                end = null
                return it
            }
            delay(2)
        }
    }

    override suspend fun prompt(id: String, prompt: JSONArray) {
        promptFailure?.let { throw it }
        prompts += prompt.getJSONObject(0).getString("text")
        lastPrompt = prompt
        event(id, JSONObject().put("kind", "prompt").put("prompt", prompt).toString())
    }

    override suspend fun cancel(id: String) {
        calls += "cancel $id"
        event(id, """{"kind": "turn_end", "stop_reason": "cancelled"}""")
    }

    override suspend fun answer(id: String, request: Long, result: JSONObject) {
        calls += "answer $request"
        event(id, JSONObject().put("kind", "answered").put("request", request).put("result", result).toString())
    }

    override suspend fun setOption(id: String, option: String, value: Any) {
        calls += "option $option $value"
    }

    override suspend fun stop(id: String) {
        calls += "stop $id"
    }

    override suspend fun delete(id: String) {
        check()
        entries.removeAll { it.id == id }
        events -= id
    }

    override suspend fun list(folder: HostPath): List<AgentEntry> {
        check()
        return entries.toList()
    }
}

class AgentsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val root = HostPath("/p")
    private val disk = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val storage by lazy { AppStorage(folder.root).project(root) }
    private val files = FakeFiles()
    private val host = FakeAgents()
    private val notices = Notices()
    private val opened = mutableListOf<String>()
    private var isTrusted = true

    private class Setup(val agents: Agents, val editors: Editors)

    @After
    fun stop() = disk.close()

    private fun run(test: suspend Setup.() -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val editors = Editors(scope, files, storage, notices, disk) { bytes, _ -> FakeText(bytes) }
        val agents = Agents(scope, host, root, editors, notices, { isTrusted }, { "my agent 'a b'" }, { opened += it })
        try {
            editors.restore(storage.session())
            Setup(agents, editors).test()
        } finally {
            scope.cancel()
        }
    }

    private suspend fun Setup.openFirst(): AgentSession {
        agents.onConnected()
        until { agents.sessions.isNotEmpty() }
        val session = agents.sessions.first()
        agents.open(session)
        until { session.isLoaded }
        return session
    }

    private fun Setup.type(session: AgentSession, text: String) {
        session.draft = TextFieldValue(text)
        agents.send(session)
    }

    private suspend fun Setup.edit(path: String, text: String) {
        val wanted = HostPath(path)
        editors.open(wanted, keep = true)
        until { editors.active?.path == wanted && editors.active?.text != null }
        val file = editors.active!!
        (file.text as FakeText).type(text)
        editors.onChanged(file)
    }

    @Test
    fun commandLinesAreSplitIntoArguments() {
        assertEquals(listOf("opencode", "acp"), words("  opencode   acp "))
        assertEquals(listOf("a b", "", "c'd"), words("'a b' '' \"c'd\""))
        assertEquals(emptyList<String>(), words("  "))
    }

    @Test
    fun aMessageWaitsForTheAgentToStart() = run {
        agents.start()
        until { agents.active?.isLoaded == true }
        val session = agents.active!!
        type(session, "hello")
        delay(50)
        assertTrue(session.isSending)
        assertTrue(host.prompts.isEmpty())
        host.event(session.id, """{"kind": "state", "state": "ready"}""")
        until { host.prompts == listOf("hello") && !session.isSending }
        assertEquals("", session.draft.text)
        assertEquals(listOf("open [my, agent, a b]"), host.calls)
    }

    @Test
    fun aStoppedAgentIsStartedAgainForAMessage() = run {
        host.add("a", "ready", "stopped")
        val session = openFirst()
        type(session, "go on")
        until { host.prompts == listOf("go on") }
        assertEquals(listOf("resume a"), host.calls)
    }

    @Test
    fun givingUpKeepsTheText() = run {
        host.add("a", "starting")
        val session = openFirst()
        type(session, "hello")
        agents.cancel(session)
        until { !session.isSending }
        host.event("a", """{"kind": "state", "state": "ready"}""")
        until { session.transcript.state == AgentState.Ready }
        delay(30)
        assertEquals("hello", session.draft.text)
        assertTrue(host.prompts.isEmpty())
    }

    @Test
    fun aRefusedMessageStaysInTheField() = run {
        host.add("a", "ready")
        host.promptFailure = HostException("disconnected", "")
        val session = openFirst()
        type(session, "hello")
        until { notices.current != null && !session.isSending }
        assertEquals(R.string.could_not_send, notices.current?.message?.id)
        assertEquals("hello", session.draft.text)
    }

    @Test
    fun attachmentsGoWithOneMessage() = run {
        host.add("a", "ready")
        val session = openFirst()
        val file = FileContext(HostPath("/p/a"))
        agents.attach(file)
        agents.attach(file)
        assertEquals(1, agents.context.size)
        host.promptFailure = HostException("disconnected", "")
        type(session, "hello")
        until { notices.current != null && !session.isSending }
        assertEquals(1, agents.context.size)
        host.promptFailure = null
        agents.send(session)
        until { host.prompts.isNotEmpty() && !session.isSending }
        assertEquals("resource_link", host.lastPrompt?.getJSONObject(1)?.getString("type"))
        assertEquals(0, agents.context.size)
    }

    @Test
    fun imagesAreKeptBackFromAnAgentWithoutThem() = run {
        host.add("a", "ready")
        val session = openFirst()
        agents.attach(ImageContext("a.png", "image/png", "AAAA"))
        type(session, "hello")
        until { notices.current != null && !session.isSending }
        assertEquals(R.string.agent_takes_no_images, notices.current?.message?.id)
        assertEquals("hello", session.draft.text)
        assertEquals(1, agents.context.size)
        assertEquals(emptyList<String>(), host.prompts)
    }

    @Test
    fun unsavedTextIsSavedFirst() = run {
        files["/p/a"] = "old"
        host.add("a", "ready")
        val session = openFirst()
        edit("/p/a", "new")
        type(session, "look")
        until { host.prompts.isNotEmpty() }
        assertEquals("oldnew", files["/p/a"])
    }

    @Test
    fun nothingIsSentWhenSavingFindsAConflict() = run {
        files["/p/a"] = "old"
        host.add("a", "ready")
        val session = openFirst()
        edit("/p/a", "mine")
        files["/p/a"] = "theirs"
        type(session, "look")
        until { notices.current != null && !session.isSending }
        assertTrue(host.prompts.isEmpty())
        assertEquals("theirs", files["/p/a"])
        assertEquals("oldmine", (editors.active!!.text as FakeText).text)
        assertEquals("look", session.draft.text)
    }

    @Test
    fun anAnswerIsSentOnce() = run {
        host.add("a", "ready")
        host.event("a", """{"kind": "prompt", "prompt": [{"type": "text", "text": "x"}]}""")
        host.event(
            "a",
            """{"kind": "request", "method": "session/request_permission", "params": {
                "options": [{"optionId": "once", "name": "Allow once", "kind": "allow_once"}],
                "toolCall": {"toolCallId": "t", "kind": "execute", "rawInput": {"command": "ls"}}}}""",
        )
        val session = openFirst()
        until { session.isWaiting }
        assertTrue(agents.needsAnswer)
        val permission = session.transcript.waiting.single() as Permission
        agents.choose(session, permission, permission.options.single())
        agents.choose(session, permission, permission.options.single())
        until { !session.isWaiting && session.answering == null }
        assertEquals(listOf("answer 3"), host.calls)
        assertFalse(agents.needsAnswer)
    }

    @Test
    fun followingGoesOnWhereItStopped() = run {
        host.add("a", "starting", "ready")
        val session = openFirst()
        until { session.transcript.last == 2L }
        host.end = AgentEnd.Behind
        until { host.attached == listOf(0L, 2L) }
        host.isConnected = false
        until { session.following?.isActive != true }
        host.isConnected = true
        host.event("a", """{"kind": "fault", "message": "x"}""")
        agents.onConnected()
        until { session.transcript.last == 3L }
        assertEquals(listOf(0L, 2L, 2L), host.attached)
        assertEquals(1, session.transcript.items.size)
    }

    @Test
    fun aDeletedSessionDisappears() = run {
        host.add("a", "ready")
        host.add("b", "ready")
        val session = openFirst()
        agents.delete(session)
        until { agents.sessions.map { it.id } == listOf("b") }
        assertNull(agents.active)
    }

    @Test
    fun aFailedDeletionKeepsTheSession() = run {
        host.add("a", "ready")
        val session = openFirst()
        host.failure = HostException("internal", "")
        agents.delete(session)
        until { notices.current != null }
        assertEquals(listOf(session), agents.sessions.toList())
    }

    @Test
    fun signingInUsesATerminalWhenTheAgentAsksForOne() = run {
        host.add("a", "ready")
        val session = openFirst()
        agents.signIn(session, SignIn("key", "Key", null, listOf("log in")))
        assertEquals(listOf("agent 'log in'"), opened)
        agents.signIn(session, SignIn("web", "Web", null, null))
        until { host.calls == listOf("authenticate web") }
    }

    @Test
    fun nothingStartsInAFolderThatIsNotTrusted() = run {
        isTrusted = false
        host.add("a", "ready")
        val session = openFirst()
        agents.start()
        type(session, "hello")
        delay(30)
        assertTrue(host.calls.isEmpty())
        assertTrue(host.prompts.isEmpty())
    }

    @Test
    fun refusingComesFirst() {
        val once = PermissionOption("1", "Once", isAllowing = true, isLasting = false)
        val always = PermissionOption("2", "Always", isAllowing = true, isLasting = true)
        val reject = PermissionOption("3", "Reject", isAllowing = false, isLasting = false)
        assertEquals(listOf(reject, always, once), inOrder(listOf(once, always, reject)))
    }
}
