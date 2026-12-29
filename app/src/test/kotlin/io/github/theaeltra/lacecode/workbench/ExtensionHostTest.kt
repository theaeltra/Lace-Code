package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.HostLanguages
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.ServerEnd
import io.github.theaeltra.lacecode.language.RpcRequest
import io.github.theaeltra.lacecode.language.Span
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private class SilentLanguages : HostLanguages {
    override suspend fun find(programs: List<String>) = emptySet<String>()

    override suspend fun run(
        folder: HostPath,
        command: List<String>,
        input: ReceiveChannel<ByteArray>,
        onMessage: (String) -> Unit,
    ): ServerEnd = awaitCancellation()

    override suspend fun rest(seconds: Int?) = Unit
}

private class FakeScreen : ExtensionScreen {
    val done = mutableListOf<String>()
    var problem: String? = null

    override suspend fun show(path: HostPath, span: Span?, keep: Boolean): Boolean {
        done += "show ${path.text} $keep"
        return path.text != "/gone"
    }

    override fun select(path: HostPath, span: Span) {
        done += "select ${path.text} ${span.start.line}"
    }

    override suspend fun save(path: HostPath): Boolean {
        done += "save ${path.text}"
        return true
    }

    override fun insertSnippet(path: HostPath, span: Span?, body: String) = false

    override suspend fun changeSetting(key: String, value: Any?, language: String?, isForProject: Boolean): String? {
        done += "set $key $value $isForProject"
        return problem
    }

    override fun clipboard() = "copied"

    override fun putOnClipboard(text: String) {
        done += "copy $text"
    }

    override fun openLink(address: String): Boolean {
        done += "link $address"
        return true
    }

    override fun runInTerminal(id: String, name: String, folder: HostPath?, line: String) {
        done += "$name in ${folder?.text}: $line"
    }

    override fun run(command: String) = command == "workbench.action.files.save"
}

class ExtensionHostTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val disk = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val notices = Notices()
    private val screen = FakeScreen()
    private val sent = mutableListOf<JSONObject>()

    @After
    fun stop() = disk.close()

    private fun run(test: suspend (ExtensionHost) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val storage = AppStorage(folder.root).project(HostPath("/p"))
        val editors = Editors(scope, FakeFiles(), storage, notices, disk) { bytes, _ -> FakeText(bytes) }
        val servers = LanguageServers(
            scope = scope,
            host = SilentLanguages(),
            root = HostPath("/p"),
            editors = editors,
            isAllowed = { true },
            processOfHost = { null },
            languageOf = { null },
        )
        val set = ProgramSet(HostPath("/x/main.mjs"), HostPath("/x/storage"), listOf(HostPath("/x/one")))
        try {
            test(ExtensionHost(set, scope, servers, screen, notices, { JSONObject() }, { false }))
        } finally {
            scope.cancel()
        }
    }

    private fun ExtensionHost.tell(method: String, params: String) = onNotification(method, JSONObject(params))

    private fun ExtensionHost.ask(method: String, params: String) =
        onRequest(RpcRequest(method, JSONObject(params), sent.size, sent::add))

    @Test
    fun theProgramLearnsWhatToRun() = run { host ->
        assertEquals(listOf("node", "/x/main.mjs"), host.known.command)
        assertEquals("/x/one", host.options().getJSONArray("extensions").getString(0))
        assertEquals("/x/storage", host.options().getString("storage"))
    }

    @Test
    fun aMessageStaysUntilItIsAnsweredOnce() = run { host ->
        assertTrue(host.ask("window/showMessageRequest", """{"type": 2, "message": "Sure?", "actions": [{"title": "Yes"}]}"""))
        val question = host.questions.single() as MessageQuestion
        assertEquals(listOf("Yes"), question.actions)
        host.answer(question, JSONObject().put("title", "Yes"))
        host.answer(question, null)
        assertEquals("Yes", sent.single().getJSONObject("result").getString("title"))
        assertTrue(host.questions.isEmpty())
    }

    @Test
    fun aQuestionIsUpdatedAndTakenBack() = run { host ->
        host.ask("lace/pick", """{"id": 3, "items": [], "isBusy": true}""")
        host.tell("lace/updateQuestion", """{"id": 3, "items": [{"label": "$(git-branch) main", "description": null}]}""")
        val question = host.questions.single() as PickQuestion
        assertEquals("main", question.items.single().label)
        assertNull(question.items.single().description)
        assertTrue(!question.isBusy)
        host.tell("lace/closeQuestion", """{"id": 3}""")
        assertTrue(host.questions.isEmpty())
        assertTrue(sent.single().isNull("result"))
    }

    @Test
    fun whatExtensionsShowIsGoneWhenTheProgramEnds() = run { host ->
        val marked = mutableListOf<HostPath>()
        host.onLines = { marked += it }
        host.tell("lace/extensions", """{"extensions": [{"id": "a.b", "state": "failed", "error": "no", "output": "B"}]}""")
        host.tell("lace/commands", """{"commands": [{"command": "b.go", "title": "Go", "category": "B", "isEnabled": true}]}""")
        host.tell("lace/status", """{"items": [{"id": 1, "text": "$(git-commit) Ana", "canClick": true}]}""")
        host.tell("lace/progress", """{"id": 1, "title": "Reading", "message": "a.rs", "canCancel": true}""")
        host.tell("lace/decorations", """{"uri": "file:///p/a.rs", "items": [{"line": 4, "text": "by Ana"}]}""")
        assertEquals(Report(ProgramState.Failed, "no", "B"), host.reports["a.b"])
        assertEquals("B: Go", host.commands.single().label)
        assertEquals("Ana", host.status.single().text)
        assertEquals("Reading: a.rs", host.work[1]?.text)
        assertEquals("by Ana", host.lines[HostPath("/p/a.rs")]?.get(4)?.single()?.text)

        host.onEnd()
        assertTrue(host.reports.isEmpty() && host.commands.isEmpty() && host.status.isEmpty())
        assertTrue(host.work.isEmpty() && host.lines.isEmpty())
        assertEquals(List(2) { HostPath("/p/a.rs") }, marked)
    }

    @Test
    fun aTerminalRunsWholeLines() = run { host ->
        host.tell("lace/terminal", """{"id": 1, "event": "open", "name": "Lint", "cwd": "/p"}""")
        host.tell("lace/terminal", """{"id": 1, "event": "text", "text": "npm "}""")
        assertTrue(screen.done.isEmpty())
        host.tell("lace/terminal", """{"id": 1, "event": "text", "text": "test\n"}""")
        assertEquals(listOf("Lint in /p: npm test"), screen.done)
    }

    @Test
    fun requestsReachTheScreenAndUnknownOnesAreLeft() = run { host ->
        assertTrue(!host.ask("lace/unknown", "{}"))
        assertTrue(!host.ask("lace/command", """{"command": "some.other", "arguments": []}"""))
        assertTrue(host.ask("lace/command", """{"command": "workbench.action.files.save", "arguments": []}"""))
        assertTrue(host.ask("lace/clipboard", "{}"))
        assertEquals("copied", sent.last().getJSONObject("result").getString("text"))

        host.ask("lace/show", """{"uri": "file:///p/a.rs", "isPreview": false}""")
        host.ask("lace/show", """{"uri": "file:///gone"}""")
        until { sent.size == 4 }
        assertEquals(listOf("show /p/a.rs true", "show /gone false"), screen.done)
        assertTrue(sent[3].has("error"))

        screen.problem = "broken"
        host.ask("lace/setting", """{"key": "a.b", "value": 3, "target": "project"}""")
        until { sent.size == 5 }
        assertEquals("set a.b 3 true", screen.done.last())
        assertEquals("broken", sent[4].getJSONObject("error").getString("message"))
    }

    @Test
    fun aPlainMessageIsANotice() = run { host ->
        host.tell("window/showMessage", """{"type": 3, "message": "Done"}""")
        assertEquals(R.string.extension_says, notices.current?.message?.id)
        assertEquals(listOf<Any>("Done"), notices.current?.message?.args)
    }

    @Test
    fun iconsAreLeftOutOfTexts() {
        assertEquals("Ana", plainLabel("$(git-commit) Ana"))
        assertEquals("sync", plainLabel("$(sync~spin)"))
        assertEquals("\$100", plainLabel("\$100"))
    }
}
