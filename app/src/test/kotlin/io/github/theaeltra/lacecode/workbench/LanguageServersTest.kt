package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostLanguages
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.ServerEnd
import io.github.theaeltra.lacecode.language.KnownServer
import io.github.theaeltra.lacecode.language.RpcRequest
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private class FakeGuest : ServerGuest {
    override val known = KnownServer("Extensions", listOf("node"), emptySet(), "")
    val told = mutableListOf<String>()

    override fun options() = JSONObject().put("storage", "/s")
    override fun onReady() { told += "ready" }
    override fun onEnd() { told += "end" }
    override fun onNotification(method: String, params: Any?) { told += method }
    override fun onRequest(request: RpcRequest) = false
}

/** One run of a server that answers everything. */
private class Run(val command: String, val onMessage: (String) -> Unit) {
    val sent = mutableListOf<JSONObject>()
    val end = CompletableDeferred<ServerEnd>()
    val methods get() = sent.map { it.getString("method") }

    fun publish(version: Long, vararg messages: String) {
        val range = """{"start": {"line": 0, "character": 0}, "end": {"line": 0, "character": 1}}"""
        val list = messages.joinToString { """{"range": $range, "message": "$it"}""" }
        val params = """{"uri": "file:///p/a.rs", "version": $version, "diagnostics": [$list]}"""
        onMessage("""{"method": "textDocument/publishDiagnostics", "params": $params}""")
    }
}

private class FakeLanguages : HostLanguages {
    val runs = mutableListOf<Run>()
    val rests = mutableListOf<Int?>()
    var starts = 0

    /** The error of the next starts. */
    var failure: String? = null

    /** What it answers to `initialize` instead of its abilities. */
    var refusal: String? = null

    /** Whether it answers once it is told about another TypeScript. */
    var takesSpare = false

    override suspend fun find(programs: List<String>) = programs.toSet()

    override suspend fun run(
        folder: HostPath,
        command: List<String>,
        input: ReceiveChannel<ByteArray>,
        onMessage: (String) -> Unit,
    ): ServerEnd = coroutineScope {
        starts++
        failure?.let { throw HostException(it, it) }
        val run = Run(command.first(), onMessage)
        runs += run
        val reader = launch {
            for (part in input) {
                val message = JSONObject(String(part))
                run.sent += message
                answer(run, message)
            }
        }
        try {
            run.end.await()
        } finally {
            reader.cancel()
        }
    }

    private fun answer(run: Run, message: JSONObject) {
        val method = message.getString("method")
        if (method == "exit") run.end.complete(ServerEnd())
        if (!message.has("id")) return
        val answer = JSONObject().put("id", message.get("id"))
        val hasSpare = message.optJSONObject("params")?.optJSONObject("initializationOptions")?.has("tsserver") == true
        val refusal = refusal.takeUnless { takesSpare && hasSpare }
        when {
            method != "initialize" -> answer.put("result", JSONObject().put("method", method))
            refusal != null -> answer.put("error", JSONObject().put("code", -32603).put("message", refusal))
            else -> answer.put(
                "result",
                JSONObject("""{"capabilities": {"textDocumentSync": {"change": 2, "save": true}, "hoverProvider": true}}"""),
            )
        }
        run.onMessage(answer.toString())
    }

    override suspend fun rest(seconds: Int?) {
        rests += seconds
    }
}

class LanguageServersTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val disk = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val files = FakeFiles().also { it["/p/a.rs"] = "one" }
    private val host = FakeLanguages()
    private val storage by lazy { AppStorage(folder.root).project(HostPath("/p")) }
    private var isAllowed = true
    private var usesKnown = true
    private var spare: HostPath? = null

    @After
    fun stop() = disk.close()

    private class Setup(val editors: Editors, val servers: LanguageServers, val file: OpenFile) {
        val text get() = file.text as FakeText
        val server get() = servers.serverFor(file)

        fun type(added: String) {
            text.type(added)
            servers.onEdited(file)
        }

        suspend fun ready() {
            servers.update()
            until { servers.abilities(file) != null }
        }
    }

    private fun run(test: suspend Setup.() -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val editors = Editors(scope, files, storage, Notices(), disk) { bytes, _ -> FakeText(bytes) }
        val servers = LanguageServers(
            scope = scope,
            host = host,
            root = HostPath("/p"),
            editors = editors,
            isAllowed = { isAllowed },
            processOfHost = { 7 },
            languageOf = { if (it.endsWith(".rs")) "rust" else null },
            findPackage = { spare },
            usesKnown = { usesKnown },
        )
        try {
            editors.restore(storage.session())
            editors.open(HostPath("/p/a.rs"), keep = true)
            until { editors.active?.text != null }
            Setup(editors, servers, editors.active!!).test()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun theServerLearnsTheTextAndItsChanges() = run {
        ready()
        val run = host.runs.single()
        until { run.sent.size == 3 }
        assertEquals(listOf("initialize", "initialized", "textDocument/didOpen"), run.methods)
        assertEquals(7, run.sent[0].getJSONObject("params").getInt("processId"))
        val document = run.sent[2].getJSONObject("params").getJSONObject("textDocument")
        assertEquals("one", document.getString("text"))
        assertEquals("rust", document.getString("languageId"))
        type(" two")
        type(" three")
        until { run.sent.size == 4 }
        val change = run.sent[3].getJSONObject("params")
        assertEquals("one two three", change.getJSONArray("contentChanges").getJSONObject(0).getString("text"))
        assertEquals(text.version, change.getJSONObject("textDocument").getLong("version"))
    }

    @Test
    fun anotherTypeScriptIsUsedWhenTheUsualOneIsMissing() = run {
        host.refusal = "no TypeScript"
        host.takesSpare = true
        spare = HostPath("/usr/tsserver.js")
        ready()
        assertEquals(1, host.runs.size)
        val options = host.runs.single().sent[1].getJSONObject("params").getJSONObject("initializationOptions")
        assertEquals("/usr/tsserver.js", options.getJSONObject("tsserver").getString("path"))
    }

    @Test
    fun aQuestionComesAfterAllChanges() = run {
        ready()
        type("!")
        val answer = servers.ask(file, "textDocument/hover") { put("position", JSONObject()) }
        assertEquals("textDocument/hover", (answer as JSONObject).getString("method"))
        assertEquals(listOf("textDocument/didChange", "textDocument/hover"), host.runs.single().methods.takeLast(2))
        servers.onSaved(file)
        until { host.runs.single().methods.last() == "textDocument/didSave" }
    }

    @Test
    fun problemsOfAnOlderTextWait() = run {
        ready()
        val run = host.runs.single()
        run.publish(text.version, "bad")
        until { servers.errors == 1 }
        assertEquals(5, text.marks.size)
        assertEquals("bad", servers.problems(file).single().message)
        val old = text.version
        type("!")
        run.publish(old, "bad", "worse")
        delay(100)
        assertEquals(1, servers.errors)
        // The server says nothing about the new text, so what it said last still counts.
        until { servers.errors == 2 }
        run.publish(text.version)
        until { servers.errors == 0 }
        assertEquals(0, text.marks.size)
    }

    @Test
    fun aServerThatRefusesSaysWhyAndCanBeRestarted() = run {
        host.refusal = "no TypeScript"
        servers.update()
        until { server?.state == ServerState.Failed }
        assertEquals("no TypeScript", server?.problem)
        servers.update()
        assertEquals(1, host.starts)
        host.refusal = null
        servers.restart(server!!)
        until { servers.abilities(file) != null }
        assertNull(server?.problem)
    }

    @Test
    fun aMissingServerIsNotTriedAgainByItself() = run {
        host.failure = "tool_missing"
        servers.update()
        until { server?.state == ServerState.Missing }
        servers.update()
        delay(20)
        assertEquals(1, host.starts)
    }

    @Test
    fun aCrashedServerComesBackWithTheText() = run {
        ready()
        type("!")
        host.runs[0].end.complete(ServerEnd(words = "boom"))
        until { host.runs.size == 2 && host.runs[1].sent.size == 3 }
        val document = host.runs[1].sent[2].getJSONObject("params").getJSONObject("textDocument")
        assertEquals("one!", document.getString("text"))
    }

    @Test
    fun aRestedServerStartsWhenTheAppIsBack() = run {
        ready()
        servers.onAway()
        until { host.rests == listOf<Int?>(LanguageServers.AWAY_SECONDS) }
        host.runs[0].end.complete(ServerEnd(isRested = true))
        until { server?.state == ServerState.Resting }
        servers.onBack()
        until { host.runs.size == 2 && servers.abilities(file) != null }
    }

    @Test
    fun withoutTrustEveryServerEnds() = run {
        ready()
        host.runs[0].publish(text.version, "bad")
        until { text.marks.isNotEmpty() }
        isAllowed = false
        servers.update()
        assertNull(server)
        assertEquals(0, text.marks.size)
        assertEquals(0, servers.errors)
        until { host.runs[0].end.isCompleted }
        assertEquals(listOf("shutdown", "exit"), host.runs[0].methods.takeLast(2))
        servers.update()
        assertEquals(1, host.starts)
    }

    @Test
    fun extensionsWorkNextToTheLanguageServer() = run {
        ready()
        val guest = FakeGuest()
        servers.guest = guest
        type("!")
        servers.update()
        until { host.runs.size == 2 && host.runs[1].methods.lastOrNull() == "textDocument/didOpen" }
        val (first, second) = host.runs
        assertEquals("node", second.command)
        assertEquals("/s", second.sent[0].getJSONObject("params").getJSONObject("initializationOptions").getString("storage"))
        // The first one learned the change before the second one got the whole text.
        assertEquals("textDocument/didChange", first.methods.last())
        val opened = second.sent.last().getJSONObject("params").getJSONObject("textDocument")
        assertEquals("one!", opened.getString("text"))

        first.publish(text.version, "from the server")
        second.publish(text.version, "from ESLint", "again")
        until { servers.errors == 3 }
        assertEquals(15, text.marks.size)
        second.publish(text.version)
        until { servers.errors == 1 }
        assertEquals("from the server", servers.problems(file).single().message)

        type("?")
        until { first.methods.last() == "textDocument/didChange" && second.methods.last() == "textDocument/didChange" }
        assertNull(servers.abilities(file, "documentFormattingProvider"))
        second.onMessage(
            """{"method": "lace/abilities", "params": {"uri": "file:///p/a.rs",
                "capabilities": {"documentFormattingProvider": true, "hoverProvider": true},
                "formatters": [{"id": "esbenp.prettier-vscode", "name": "Prettier"}]}}""",
        )
        until { servers.formatters(file).isNotEmpty() }
        assertEquals(listOf(Formatter("esbenp.prettier-vscode", "Prettier")), servers.formatters(file))
        servers.ask(file, "textDocument/hover")
        assertEquals("textDocument/hover", first.methods.last())
        servers.ask(file, "textDocument/formatting")
        assertEquals("textDocument/formatting", second.methods.last())

        second.onMessage("""{"method": "lace/status", "params": {}}""")
        until { "lace/status" in guest.told }
        servers.guest = null
        servers.update()
        until { second.end.isCompleted }
        assertEquals(listOf("ready", "lace/status", "end"), guest.told)
        assertTrue(servers.formatters(file).isEmpty())
        assertEquals(ServerState.Ready, server?.state)
    }

    @Test
    fun extensionsRunWithoutLanguageServers() = run {
        usesKnown = false
        servers.guest = FakeGuest()
        servers.update()
        until { host.runs.singleOrNull()?.methods?.lastOrNull() == "textDocument/didOpen" }
        assertEquals("node", host.runs.single().command)
        assertNull(server)
    }

    @Test
    fun aClosedFileIsForgotten() = run {
        ready()
        editors.closeNow(file)
        servers.update()
        until { host.runs[0].methods.last() == "textDocument/didClose" }
        assertTrue(servers.problems().isEmpty())
    }
}
