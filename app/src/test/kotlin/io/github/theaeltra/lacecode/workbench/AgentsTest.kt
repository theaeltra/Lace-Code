package io.github.theaeltra.lacecode.workbench

import androidx.compose.ui.text.input.TextFieldValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.AgentState
import io.github.theaeltra.lacecode.agent.ChangeKind
import io.github.theaeltra.lacecode.agent.ChangedFile
import io.github.theaeltra.lacecode.agent.FileContext
import io.github.theaeltra.lacecode.agent.ImageContext
import io.github.theaeltra.lacecode.agent.ModelService
import io.github.theaeltra.lacecode.agent.Permission
import io.github.theaeltra.lacecode.agent.PermissionOption
import io.github.theaeltra.lacecode.agent.SignIn
import io.github.theaeltra.lacecode.agent.UserMessage
import io.github.theaeltra.lacecode.agent.secretOf
import io.github.theaeltra.lacecode.editor.DiffChange
import io.github.theaeltra.lacecode.editor.TextDiff
import io.github.theaeltra.lacecode.host.AgentEnd
import io.github.theaeltra.lacecode.host.AgentEntry
import io.github.theaeltra.lacecode.host.Discarded
import io.github.theaeltra.lacecode.host.HostAgents
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.Reverted
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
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

private const val READY = """{"kind": "state", "state": "ready"}"""
private const val END = """{"kind": "turn_end", "stop_reason": "end_turn"}"""
private const val NEEDS_KEY = """{"kind": "state", "state": "failed", "code": "auth_required"}"""

/** Keeps the events of each session, as the host does. */
private class FakeAgents : HostAgents {
    val entries = mutableListOf<AgentEntry>()
    val events = HashMap<String, MutableList<JSONObject>>()
    val calls = mutableListOf<String>()
    val prompts = mutableListOf<String>()
    var lastPrompt: JSONArray? = null
    val answers = mutableListOf<JSONObject>()
    val attached = mutableListOf<Long>()
    var failure: HostException? = null
    var promptFailure: HostException? = null
    var rewindFailure: HostException? = null

    /** Ends the attachments once. */
    var end: AgentEnd? = null
    var isConnected = true
    val originals = HashMap<String, String>()

    /** The built-in agent, and whether its process has keys. */
    var needsKeys = false
    var hasKeys = false
    var onRevert: suspend (List<String>) -> Reverted = { Reverted(emptyList(), emptyList()) }

    fun add(id: String, vararg states: String, command: String = "agent") {
        entries += AgentEntry(id, HostPath("/p"), listOf(command), null, "stopped", false, 0, 0)
        for (state in states) event(id, """{"kind": "state", "state": "$state"}""")
    }

    fun event(id: String, json: String) {
        val events = events.getOrPut(id, ::mutableListOf)
        val event = JSONObject(json)
        events += event.put("n", events.size + 1).put("at", event.optLong("at"))
    }

    private fun check() {
        if (!isConnected) throw HostException("disconnected", "")
        failure?.let { throw it }
    }

    override suspend fun open(folder: HostPath, command: List<String>): String {
        check()
        calls += "open $command"
        val id = "new${entries.size}"
        entries += AgentEntry(id, folder, command, null, "starting", false, 0, 0)
        event(id, """{"kind": "state", "state": "starting"}""")
        if (command == listOf("lace")) {
            event(id, if (hasKeys) READY else NEEDS_KEY)
        }
        return id
    }

    override suspend fun resume(id: String) {
        check()
        calls += "resume $id"
        event(id, """{"kind": "state", "state": "starting"}""")
        event(id, if (needsKeys && !hasKeys) NEEDS_KEY else READY)
    }

    override suspend fun authenticate(id: String, method: String, secret: JSONObject?) {
        calls += "authenticate $method"
        if (secret == null) return
        hasKeys = secret.getJSONArray("services").length() > 0
        event(id, """{"kind": "state", "state": "starting"}""")
        event(id, if (hasKeys) READY else NEEDS_KEY)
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

    override suspend fun rewind(id: String, turn: Long) {
        rewindFailure?.let { throw it }
        calls += "rewind $turn"
        event(id, """{"kind": "rewound", "turn": $turn}""")
    }

    override suspend fun answer(id: String, request: Long, result: JSONObject) {
        calls += "answer $request"
        answers += result
        event(id, JSONObject().put("kind", "answered").put("request", request).put("result", result).toString())
    }

    override suspend fun setOption(id: String, option: String, value: Any) {
        calls += "option $option $value"
    }

    override suspend fun stop(id: String) {
        calls += "stop $id"
        event(id, """{"kind": "state", "state": "stopped", "code": "stopped"}""")
    }

    override suspend fun delete(id: String) {
        check()
        entries.removeAll { it.id == id }
        events -= id
    }

    override suspend fun original(id: String, turn: Long, path: String) = originals[path]?.toByteArray()

    override suspend fun revert(id: String, folder: HostPath, turn: Long, paths: List<String>): Reverted {
        calls += "revert $turn $paths"
        return onRevert(paths)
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
    private var command = "my agent 'a b'"
    private var keys: JSONObject? = null

    /** Whether a turn was running each time the keys could be renewed. */
    private val renewals = mutableListOf<Boolean>()
    private var isRenewed = false

    private var browse: suspend (JSONObject) -> JSONObject = { JSONObject() }

    /** How often the terminals had to be looked at. */
    private var looks = 0

    private class Setup(val scope: CoroutineScope, val agents: Agents, val editors: Editors)

    @After
    fun stop() = disk.close()

    private fun run(test: suspend Setup.() -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val editors = Editors(scope, files, storage, notices, disk) { bytes, _ -> FakeText(bytes) }
        lateinit var agents: Agents
        agents = Agents(
            scope,
            host,
            root,
            files,
            editors,
            notices,
            isTrusted = { isTrusted },
            command = { command },
            openTerminal = { opened += it },
            secret = { keys },
            renewKeys = { isRunning ->
                renewals += isRunning
                if (isRenewed) agents.onKeysRenewed()
                isRenewed = false
            },
            browse = { browse(it) },
            onTerminals = { looks++ },
        )
        try {
            editors.restore(storage.session())
            Setup(scope, agents, editors).test()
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
    fun aCommandInATerminalIsPassedOn() = run {
        host.add("a", "ready")
        openFirst()
        assertEquals(0, looks)
        host.event("a", """{"kind": "terminal", "terminal": "7"}""")
        until { looks == 1 }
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
        val session = agents.active
        delay(20)
        assertTrue(host.calls.isEmpty())
        type(session, "hello")
        until { session.isLoaded }
        delay(50)
        assertTrue(session.isSending)
        assertEquals("hello", session.pending)
        assertTrue(host.prompts.isEmpty())
        host.event(session.id, """{"kind": "state", "state": "ready"}""")
        until { host.prompts == listOf("hello") && !session.isSending }
        assertEquals("", session.draft.text)
        assertNull(session.pending)
        assertEquals(listOf("open [my, agent, a b]"), host.calls)
        assertEquals(listOf(session), agents.sessions.toList())
    }

    @Test
    fun typingStartsTheAgentOnce() = run {
        val session = agents.active
        agents.prepare(session)
        agents.prepare(session)
        until { session.isLoaded }
        host.event(session.id, """{"kind": "state", "state": "ready"}""")
        type(session, "hello")
        until { host.prompts == listOf("hello") }
        assertEquals(1, host.calls.size)
    }

    @Test
    fun anOlderHostIsNamedAndTheMessageStays() = run {
        host.failure = HostException("unsupported", "")
        val session = agents.active
        type(session, "hello")
        until { notices.current != null && !session.isSending }
        assertEquals(listOf<Any>(Message(R.string.reason_host_is_older)), notices.current?.message?.args)
        assertEquals("hello", session.draft.text)
        assertTrue(session.isNew)
    }

    @Test
    fun aDraftStaysWhileAnotherConversationIsOpen() = run {
        host.add("a", "ready")
        val blank = agents.active
        blank.draft = TextFieldValue("later")
        openFirst()
        assertFalse(agents.active === blank)
        agents.start()
        assertTrue(agents.active === blank)
        assertEquals("later", agents.active.draft.text)
    }

    @Test
    fun aConversationThatHasNotBegunMovesToTheChosenAgent() = run {
        val first = agents.active
        first.draft = TextFieldValue("hi")
        agents.prepare(first)
        until { first.isLoaded }
        command = "other"
        agents.onAgentChosen()
        val second = agents.active
        assertTrue(second.isNew)
        assertEquals("hi", second.draft.text)
        until { host.entries.isEmpty() }
        // Chosen again before the host has opened it.
        agents.prepare(second)
        command = "third"
        agents.onAgentChosen()
        until { host.calls.size == 2 && host.entries.isEmpty() }
        assertEquals("hi", agents.active.draft.text)
        assertTrue(agents.active.isNew)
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

    /** A conversation with two messages, the second one with a file. */
    private suspend fun Setup.openAnswered(): AgentSession {
        host.event("a", """{"kind": "agent", "capabilities": {"_meta": {"lace": {"rewind": true}}}}""")
        host.event("a", """{"kind": "prompt", "prompt": [{"type": "text", "text": "one"}]}""")
        host.event("a", END)
        host.event(
            "a",
            """{"kind": "prompt", "prompt": [{"type": "text", "text": "two"},
                {"type": "resource_link", "uri": "file:///p/a", "name": "a"}]}""",
        )
        host.event("a", END)
        host.add("a", "ready")
        val session = openFirst()
        until { session.transcript.state == AgentState.Ready }
        return session
    }

    private fun texts(session: AgentSession) =
        session.transcript.items.filterIsInstance<UserMessage>().map { it.text }

    @Test
    fun aChangedMessageTakesThePlaceOfTheOldOne() = run {
        val session = openAnswered()
        session.draft = TextFieldValue("later")
        val message = session.transcript.items.last { it is UserMessage } as UserMessage
        agents.edit(session, message)
        assertEquals("two", session.draft.text)
        assertEquals(listOf("a"), agents.context.map { it.name })
        assertTrue(host.calls.isEmpty())
        type(session, "three")
        until { host.prompts == listOf("three") && !session.isSending }
        until { texts(session) == listOf("one", "three") }
        assertEquals(listOf("rewind ${message.key}"), host.calls)
        assertEquals("file:///p/a", host.lastPrompt?.getJSONObject(1)?.getString("uri"))
        assertNull(session.editing)
        assertEquals("later", session.draft.text)
        assertEquals(0, agents.context.size)
    }

    @Test
    fun givingUpAChangeLeavesEverything() = run {
        val session = openAnswered()
        session.draft = TextFieldValue("later")
        agents.edit(session, session.transcript.items.last { it is UserMessage } as UserMessage)
        agents.stopEditing(session)
        assertEquals("later", session.draft.text)
        assertEquals(0, agents.context.size)
        assertEquals(listOf("one", "two"), texts(session))
        assertTrue(host.calls.isEmpty())
    }

    @Test
    fun aChangeThatFailsKeepsBothTexts() = run {
        val session = openAnswered()
        session.draft = TextFieldValue("later")
        agents.edit(session, session.transcript.items.last { it is UserMessage } as UserMessage)
        host.rewindFailure = HostException("failed", "too old")
        type(session, "three")
        until { notices.current != null && !session.isSending }
        assertEquals("three", session.draft.text)
        assertEquals("later", session.editing?.draft?.text)
        assertTrue(host.prompts.isEmpty())

        host.rewindFailure = null
        host.promptFailure = HostException("disconnected", "")
        agents.send(session)
        until { host.calls.isNotEmpty() && !session.isSending }
        assertNull(session.editing)
        assertEquals("three\nlater", session.draft.text)
    }

    @Test
    fun aMessageIsSentAgain() = run {
        val session = openAnswered()
        session.draft = TextFieldValue("later")
        agents.sendAgain(session, session.transcript.items.last { it is UserMessage } as UserMessage)
        until { host.prompts == listOf("two") && !session.isSending }
        until { texts(session) == listOf("one", "two") }
        assertEquals(1, host.calls.size)
        assertEquals("resource_link", host.lastPrompt?.getJSONObject(1)?.getString("type"))
        assertEquals("later", session.draft.text)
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
        assertTrue(agents.active.isNew)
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

    private fun useBuiltIn(vararg names: String) {
        command = "lace"
        host.needsKeys = true
        keys = if (names.isEmpty()) null else secretOf(names.map { ModelService(it, it, "claude", "https://a", "k") })
    }

    private fun Setup.type(text: String): AgentSession {
        agents.start()
        return agents.active.also { it.draft = TextFieldValue(text) }
    }

    @Test
    fun theBuiltInAgentGetsTheKeysByItself() = run {
        useBuiltIn("claude")
        val session = type("Hello")
        agents.send(session)
        until { host.prompts == listOf("Hello") }
        assertEquals(listOf("open [lace]", "authenticate key"), host.calls)
        assertEquals(AgentState.Ready, session.transcript.state)
    }

    @Test
    fun aConversationThatWasNeverUsedIsTakenOver() = run {
        useBuiltIn("claude")
        host.add("a", "stopped", command = "lace")
        val session = type("Hello")
        agents.send(session)
        until { host.prompts == listOf("Hello") }
        assertEquals("a", session.id)
        assertTrue(host.calls.none { it.startsWith("open") })
        assertEquals(listOf(session), agents.sessions.toList())
    }

    @Test
    fun withoutKeysTheMessageStays() = run {
        useBuiltIn()
        val session = type("Hello")
        agents.send(session)
        until { !session.isSending }
        assertEquals("Hello", session.draft.text)
        assertEquals("auth_required", session.transcript.code)
        assertTrue(host.prompts.isEmpty())
        assertTrue("authenticate key" !in host.calls)

        useBuiltIn("claude")
        agents.onKeysChanged()
        until { session.transcript.state == AgentState.Ready }
        agents.send(session)
        until { host.prompts == listOf("Hello") }
    }

    @Test
    fun changedAndDeletedKeysReachARunningAgent() = run {
        useBuiltIn("claude")
        val session = type("Hello")
        agents.prepare(session)
        until { session.transcript.state == AgentState.Ready && !session.isWaking }
        host.calls.clear()
        agents.onKeysChanged()
        until { host.calls.size == 2 && session.transcript.state == AgentState.Ready && !session.isWaking }
        assertEquals(listOf("stop ${session.id}", "authenticate key"), host.calls)

        useBuiltIn()
        agents.onKeysChanged()
        until { session.transcript.code == "auth_required" && !session.isWaking }
        assertEquals(false, host.hasKeys)
    }

    @Test
    fun renewedKeysReachTheAgentBeforeTheMessage() = run {
        useBuiltIn("claude")
        val session = type("Hello")
        agents.send(session)
        until { session.isRunning && !session.isSending }
        host.event(session.id, END)
        until { !session.isRunning }
        host.calls.clear()
        isRenewed = true
        session.draft = TextFieldValue("Again")
        agents.send(session)
        until { host.prompts == listOf("Hello", "Again") }
        assertEquals(listOf("stop ${session.id}", "authenticate key"), host.calls)
        assertEquals(listOf(false, false), renewals)
    }

    @Test
    fun aRefusedKeyIsHandedOverAgain() = run {
        useBuiltIn("claude")
        val session = type("Hello")
        agents.send(session)
        until { session.isRunning && !session.isSending }
        host.calls.clear()
        host.event(session.id, """{"kind": "turn_end", "error": {"code": "auth_required", "message": "no"}}""")
        until { !session.isRunning }
        session.draft = TextFieldValue("Again")
        agents.send(session)
        until { host.prompts == listOf("Hello", "Again") }
        assertEquals(listOf("stop ${session.id}", "authenticate key"), host.calls)
    }

    @Test
    fun otherAgentsKeepTheirOwnKeys() = run {
        host.add("a", "ready")
        val session = openFirst()
        type(session, "hello")
        until { host.prompts == listOf("hello") }
        assertTrue(renewals.isEmpty())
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

    private fun changed(path: String, kind: ChangeKind = ChangeKind.Changed) = ChangedFile(path, kind, 1, 1, canRevert = true)

    @Test
    fun revertingCanBeUndone() = run {
        host.add("a", "ready")
        val session = openFirst()
        files["/p/a"] = "of the turn"
        host.onRevert = {
            val id = files.trash(HostPath("/p/a"))
            files["/p/a"] = "before"
            Reverted(listOf(Discarded(HostPath("/p/a"), id)), emptyList())
        }
        agents.revert(session, 2, listOf(changed("a")))
        until { notices.current != null }
        assertEquals(R.string.reverted_one, notices.current?.message?.id)
        assertEquals(Decision.Reverted, session.decisions[2L to "a"])
        notices.current!!.action!!.run()
        until { files["/p/a"] == "of the turn" && session.decisions.isEmpty() }
    }

    @Test
    fun unsavedTextIsNotReverted() = run {
        host.add("a", "ready")
        val session = openFirst()
        files["/p/a"] = "old"
        edit("/p/a", "mine")
        agents.revert(session, 2, listOf(changed("a")))
        until { notices.current != null }
        assertEquals(R.string.not_reverted, notices.current?.message?.id)
        assertTrue(host.calls.none { it.startsWith("revert") })
        assertEquals("oldmine", (editors.active!!.text as FakeText).text)
    }

    @Test
    fun filesThatChangedAgainAreCounted() = run {
        host.add("a", "ready")
        val session = openFirst()
        files["/p/a"] = "x"
        host.onRevert = {
            Reverted(listOf(Discarded(HostPath("/p/a"), null)), listOf(HostException("conflict", "")))
        }
        agents.revert(session, 2, listOf(changed("a"), changed("b")))
        until { notices.current != null }
        assertEquals(R.string.reverted_some, notices.current?.message?.id)
        assertEquals(listOf<Any>(1, 1), notices.current?.message?.args)
        assertNull(session.decisions[2L to "b"])
    }

    /** Every line that differs is a change of its own. Both sides need the same number of lines. */
    private fun byLine(old: String, new: String): TextDiff {
        val pairs = old.lines().zip(new.lines())
        val changes = pairs.indices.filter { pairs[it].first != pairs[it].second }
        return TextDiff(changes.map { DiffChange(it, it + 1, it, it + 1) }, emptyList())
    }

    private suspend fun Setup.review(session: AgentSession, file: ChangedFile): TurnReview {
        val review = TurnReview(
            scope,
            agents,
            session,
            2,
            file,
            files,
            editors,
            notices,
            compare = { old, new, _ -> byLine(String(old), String(new)) },
            splice = { base, part ->
                val lines = String(base).lines()
                val source = String(part.source).lines().subList(part.sourceFirst, part.sourceEnd)
                (lines.take(part.first) + source + lines.drop(part.end)).joinToString("\n").toByteArray()
            },
        )
        review.load()
        until { review.diff != null || review.problem != null }
        return review
    }

    @Test
    fun oneChangeOfATurnIsReverted() = run {
        host.add("a", "ready")
        val session = openFirst()
        host.originals["a"] = "a\nb\nc"
        files["/p/a"] = "A\nb\nC"
        val review = review(session, changed("a"))
        review.revert(review.diff!!.changes[1])
        until { files["/p/a"] == "A\nb\nc" && review.diff?.changes?.size == 1 && review.canUndo }
        review.undo()
        until { files["/p/a"] == "A\nb\nC" && review.diff?.changes?.size == 2 }
        review.revertFile()
        until { files["/p/a"] == "a\nb\nc" && review.diff?.changes?.isEmpty() == true }
        assertTrue(host.calls.none { it.startsWith("revert") })
    }

    @Test
    fun revertingAnOpenFileChangesItsText() = run {
        host.add("a", "ready")
        val session = openFirst()
        host.originals["a"] = "a\nb"
        files["/p/a"] = "A\nB"
        editors.open(HostPath("/p/a"), keep = true)
        until { editors.active?.text != null }
        val review = review(session, changed("a"))
        review.revertFile()
        until { files["/p/a"] == "a\nb" && editors.active?.isDirty == false }
        assertEquals("a\nb", (editors.active!!.text as FakeText).text)
        until { review.canUndo }
        review.undo()
        until { files["/p/a"] == "A\nB" }
    }

    @Test
    fun aCreatedFileIsRevertedAsAWhole() = run {
        host.add("a", "ready")
        val session = openFirst()
        files["/p/new"] = "x"
        val review = review(session, changed("new", ChangeKind.Created))
        assertTrue(review.actions(review.diff!!.changes.single()).isEmpty())
        review.revertFile()
        until { "revert 2 [new]" in host.calls }
    }

    private fun step(at: Long) =
        """{"kind": "request", "method": "_lace/browser", "at": $at, "params": {"action": "read"}}"""

    @Test
    fun aStepInTheBrowserIsDoneOnce() = run {
        val steps = mutableListOf<String>()
        browse = {
            steps += it.getString("action")
            JSONObject().put("title", "Shop")
        }
        host.add("a", "ready")
        // The agent no longer waits for the first one.
        host.event("a", step(at = 1))
        host.event("a", step(System.currentTimeMillis()))
        val session = openFirst()
        until { session.transcript.steps.size == 1 }
        host.event("a", READY)
        until { session.transcript.last == 5L }
        assertEquals(listOf("read"), steps)
        assertEquals(listOf("answer 3"), host.calls)
        assertEquals("Shop", host.answers.single().getString("title"))
        assertFalse(session.isWaiting)
    }

    @Test
    fun aStepThatIsWithdrawnEnds() = run {
        var hasBegun = false
        var hasEnded = false
        browse = {
            hasBegun = true
            try {
                awaitCancellation()
            } finally {
                hasEnded = true
            }
        }
        host.add("a", "ready")
        host.event("a", step(System.currentTimeMillis()))
        openFirst()
        until { hasBegun }
        host.event("a", """{"kind": "answered", "request": 2, "withdrawn": true}""")
        until { hasEnded }
        assertTrue(host.answers.isEmpty())
    }

    @Test
    fun contentThatWasNotKeptIsNamed() = run {
        host.add("a", "ready")
        val session = openFirst()
        files["/p/a"] = "x"
        assertEquals(R.string.original_not_kept, review(session, changed("a")).problem?.id)
    }
}
