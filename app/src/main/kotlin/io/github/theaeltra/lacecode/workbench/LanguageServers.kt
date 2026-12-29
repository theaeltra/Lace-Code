package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.BuildConfig
import io.github.theaeltra.lacecode.agent.fileUri
import io.github.theaeltra.lacecode.editor.EditedText
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostLanguages
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.language.Abilities
import io.github.theaeltra.lacecode.language.Diagnostic
import io.github.theaeltra.lacecode.language.KnownServer
import io.github.theaeltra.lacecode.language.Point
import io.github.theaeltra.lacecode.language.Rpc
import io.github.theaeltra.lacecode.language.RpcFailure
import io.github.theaeltra.lacecode.language.RpcRequest
import io.github.theaeltra.lacecode.language.Severity
import io.github.theaeltra.lacecode.language.Span
import io.github.theaeltra.lacecode.language.clientCapabilities
import io.github.theaeltra.lacecode.language.diagnosticsOf
import io.github.theaeltra.lacecode.language.documentOf
import io.github.theaeltra.lacecode.language.knownServer
import io.github.theaeltra.lacecode.language.numbersOf
import io.github.theaeltra.lacecode.language.pathOf
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal enum class ServerState { Stopped, Starting, Ready, Resting, Missing, Failed }

internal class LanguageServer(val known: KnownServer) {
    var state by mutableStateOf(ServerState.Stopped)

    /** Why it failed, in its own words. */
    var problem by mutableStateOf<String?>(null)

    /** What it found in each file. The places are those of the text it knew. */
    val found = mutableStateMapOf<HostPath, List<Diagnostic>>()

    var abilities: Abilities? = null
    var rpc: Rpc? = null
    var job: Job? = null
    var idle: Job? = null
    val documents = HashMap<OpenFile, ServedText>()
    val ends = ArrayDeque<TimeSource.Monotonic.ValueTimeMark>()
}

/** An open text that a server knows. */
internal class ServedText(val path: HostPath, val text: EditedText) {
    /** The version of the text that the server has. */
    var told = -1L
    var flush: Job? = null

    /** Came for a text that had changed already. */
    var late: List<Diagnostic>? = null
    var lateJob: Job? = null
}

/**
 * Starts the language servers of the open files, and tells them about every
 * change. They run programs of the project, so nothing starts before the
 * folder is trusted. Only for the main thread.
 */
internal class LanguageServers(
    private val scope: CoroutineScope,
    private val host: HostLanguages,
    private val root: HostPath,
    private val editors: Editors,
    /** Connected, trusted, and wanted. */
    private val isAllowed: () -> Boolean,
    private val processOfHost: () -> Long?,
    private val languageOf: (fileName: String) -> String?,
    /** The first of these paths below the global Node packages that is there. */
    private val findPackage: suspend (List<String>) -> HostPath? = { null },
) {
    private val servers = mutableStateMapOf<String, LanguageServer>()

    /** Makes the changes a server asks for. */
    var onEdit: suspend (JSONObject) -> Boolean = { false }

    /** The marks of [OpenFile] or the abilities of its server changed. */
    var onMarked: (OpenFile) -> Unit = {}

    val errors by derivedStateOf { count(Severity.Error) }
    val warnings by derivedStateOf { count(Severity.Warning) }

    private fun count(severity: Severity) =
        servers.values.sumOf { server -> server.found.values.sumOf { list -> list.count { it.severity == severity } } }

    // Which servers run

    /** After anything changed that decides which servers are needed. */
    fun update() {
        if (!isAllowed()) {
            servers.values.toList().forEach(::stop)
            servers.clear()
            return
        }
        for (server in servers.values) {
            for ((file, document) in server.documents.toList()) {
                val isSame = file in editors.open && file.path == document.path && file.text === document.text
                if (!isSame || knownFor(file) !== server.known) forget(server, file, document)
            }
        }
        for (file in editors.open) {
            if (file.text == null) continue
            val known = knownFor(file) ?: continue
            val server = servers.getOrPut(known.id) { LanguageServer(known) }
            when (server.state) {
                ServerState.Stopped, ServerState.Resting -> start(server)
                ServerState.Ready -> if (file !in server.documents) introduce(server, file)
                else -> Unit
            }
        }
        for (server in servers.values.toList()) {
            val isNeeded = editors.open.any { knownFor(it) === server.known }
            if (isNeeded) {
                server.idle?.cancel()
                server.idle = null
            } else if (server.idle == null) {
                server.idle = scope.launch {
                    delay(IDLE_MS)
                    server.idle = null
                    servers.remove(server.known.id)
                    stop(server)
                }
            }
        }
    }

    private fun knownFor(file: OpenFile) = knownServer(languageOf(file.path.name))

    fun serverFor(file: OpenFile): LanguageServer? = knownFor(file)?.let { servers[it.id] }

    /** Null until the server knows the text of [file]. */
    fun abilities(file: OpenFile): Abilities? =
        serverFor(file)?.takeIf { it.state == ServerState.Ready && file in it.documents }?.abilities

    fun restart(server: LanguageServer) {
        stop(server)
        server.ends.clear()
        server.problem = null
        update()
    }

    /** The app is not visible. Android may stop it at any time, so the host keeps the clock. */
    fun onAway() = tell(AWAY_SECONDS)

    fun onBack() {
        tell(null)
        update()
    }

    private fun tell(seconds: Int?) {
        if (servers.values.none { it.job != null }) return
        scope.launch {
            try {
                host.rest(seconds)
            } catch (_: HostException) {
                // Without a connection the servers end by themselves.
            }
        }
    }

    private fun start(server: LanguageServer) {
        server.state = ServerState.Starting
        server.problem = null
        server.job = scope.launch {
            val input = Channel<ByteArray>(Channel.UNLIMITED)
            val rpc = Rpc(
                send = { input.trySend((it.toString() + "\n").toByteArray()) },
                onNotification = { method, params -> onNotification(server, method, params) },
                onRequest = { onRequest(it) },
            )
            server.rpc = rpc
            val greeting = launch { greet(server, rpc) }
            var isCrash = false
            try {
                val end = host.run(root, server.known.command, input) { line ->
                    val message = try {
                        JSONObject(line)
                    } catch (_: JSONException) {
                        return@run
                    }
                    scope.launch { rpc.receive(message) }
                }
                if (server.rpc !== rpc) return@launch
                isCrash = !end.isRested
                if (server.state != ServerState.Failed) {
                    server.state = if (end.isRested) ServerState.Resting else ServerState.Stopped
                    server.problem = (end.problem ?: end.words).trim().takeIf { it.isNotEmpty() && isCrash }
                }
            } catch (error: HostException) {
                if (server.rpc !== rpc) return@launch
                when (error.code) {
                    "tool_missing" -> server.state = ServerState.Missing
                    "disconnected" -> server.state = ServerState.Stopped
                    else -> fail(server, error.message)
                }
            } finally {
                greeting.cancel()
                input.close()
                rpc.close()
                // It may have been started again since it was told to stop.
                if (server.rpc === rpc) clear(server)
            }
            server.job = null
            if (isCrash && server.state == ServerState.Stopped) onCrash(server)
        }
    }

    private suspend fun onCrash(server: LanguageServer) {
        val now = TimeSource.Monotonic.markNow()
        server.ends.addLast(now)
        while ((now - server.ends.first()).inWholeMilliseconds > CRASH_WINDOW_MS) server.ends.removeFirst()
        if (server.ends.size >= MAX_CRASHES) return fail(server, server.problem)
        delay(CRASH_PAUSE_MS)
        update()
    }

    private fun fail(server: LanguageServer, words: String?) {
        server.state = ServerState.Failed
        server.problem = words?.trim()?.take(MAX_WORDS)
    }

    private suspend fun greet(server: LanguageServer, rpc: Rpc) {
        val folder = JSONObject().put("uri", fileUri(root)).put("name", root.name)
        val params = JSONObject()
            .put("processId", processOfHost() ?: JSONObject.NULL)
            .put("clientInfo", JSONObject().put("name", "Lace Code").put("version", BuildConfig.VERSION_NAME))
            .put("rootPath", root.text)
            .put("rootUri", fileUri(root))
            .put("workspaceFolders", JSONArray().put(folder))
            .put("capabilities", clientCapabilities())
            .putOpt("initializationOptions", server.known.options())
        val answer = try {
            try {
                rpc.request("initialize", params)
            } catch (error: RpcFailure) {
                val spare = error.takeIf { it.code != RpcFailure.GONE }?.let { findPackage(server.known.spares) }
                    ?: throw error
                // The project and Termux have no TypeScript that works, but another server brought one.
                val options = server.known.options() ?: JSONObject()
                options.put("tsserver", JSONObject().put("path", spare.text))
                rpc.request("initialize", params.put("initializationOptions", options))
            }
        } catch (error: RpcFailure) {
            if (error.code != RpcFailure.GONE) {
                fail(server, error.message)
                server.job?.cancel()
                server.job = null
            }
            return
        }
        server.abilities = Abilities((answer as? JSONObject)?.optJSONObject("capabilities") ?: JSONObject())
        rpc.notify("initialized", JSONObject())
        server.state = ServerState.Ready
        update()
    }

    private fun stop(server: LanguageServer) {
        server.idle?.cancel()
        server.idle = null
        val job = server.job
        val rpc = server.rpc
        server.job = null
        val wasReady = server.state == ServerState.Ready
        server.state = ServerState.Stopped
        // The marks go at once, the program gets a moment to end in order.
        clear(server)
        if (job == null) return
        if (!wasReady || rpc == null) return job.cancel()
        scope.launch {
            try {
                withTimeoutOrNull(GOODBYE_MS) { rpc.request("shutdown", null) }
                rpc.notify("exit", null)
                withTimeoutOrNull(GOODBYE_MS) { job.join() }
            } catch (_: RpcFailure) {
                // It ended before it could answer.
            } finally {
                job.cancel()
            }
        }
    }

    private fun clear(server: LanguageServer) {
        server.rpc = null
        server.abilities = null
        for ((file, document) in server.documents.toList()) leave(server, file, document)
        server.found.clear()
    }

    // What they know

    private fun introduce(server: LanguageServer, file: OpenFile) {
        val rpc = server.rpc ?: return
        val document = ServedText(file.path, file.text ?: return)
        document.text.forgetChanges()
        val whole = document.text.takeChanges() ?: return
        document.told = whole.getLong("version")
        server.documents[file] = document
        val item = documentOf(file.path)
            .put("languageId", languageOf(file.path.name))
            .put("version", document.told)
            .put("text", whole.getString("text"))
        rpc.notify("textDocument/didOpen", JSONObject().put("textDocument", item))
        onMarked(file)
    }

    private fun forget(server: LanguageServer, file: OpenFile, document: ServedText) {
        server.rpc?.notify("textDocument/didClose", JSONObject().put("textDocument", documentOf(document.path)))
        leave(server, file, document)
        server.found.remove(document.path)
    }

    private fun leave(server: LanguageServer, file: OpenFile, document: ServedText) {
        server.documents.remove(file)
        document.flush?.cancel()
        document.lateJob?.cancel()
        document.text.forgetChanges()
        document.text.showProblems(document.text.version, IntArray(0))
        if (file in editors.open) onMarked(file)
    }

    private fun served(file: OpenFile): Pair<LanguageServer, ServedText>? {
        val server = serverFor(file)?.takeIf { it.state == ServerState.Ready } ?: return null
        val document = server.documents[file]?.takeIf { it.text === file.text } ?: return null
        return server to document
    }

    /** After every change of the text or the selection. */
    fun onEdited(file: OpenFile) {
        val (server, document) = served(file) ?: return
        if (document.text.version == document.told) return
        document.flush?.cancel()
        document.flush = scope.launch {
            delay(FLUSH_MS)
            flush(server, document)
        }
    }

    /** Tells the server about everything that was typed. */
    private fun flush(server: LanguageServer, document: ServedText) {
        val rpc = server.rpc ?: return
        val abilities = server.abilities ?: return
        if (document.text.version == document.told) return
        if (abilities.sendsWholeText) document.text.forgetChanges()
        val changes = document.text.takeChanges() ?: return
        document.told = changes.getLong("version")
        if (abilities.wantsChanges) {
            val list = changes.optJSONArray("changes")
                ?: JSONArray().put(JSONObject().put("text", changes.getString("text")))
            val item = documentOf(document.path).put("version", document.told)
            rpc.notify("textDocument/didChange", JSONObject().put("textDocument", item).put("contentChanges", list))
        }
        waitForLate(server, document)
    }

    /** Some servers stay silent when a change makes no difference. Then what they said before is still right. */
    private fun waitForLate(server: LanguageServer, document: ServedText) {
        document.lateJob?.cancel()
        if (document.late == null) return
        document.lateJob = scope.launch {
            delay(LATE_MS)
            val late = document.late ?: return@launch
            if (document.text.version == document.told) show(server, document, late)
        }
    }

    fun onSaved(file: OpenFile) {
        val (server, document) = served(file) ?: return
        val withText = server.abilities?.savesWithText ?: return
        flush(server, document)
        val params = JSONObject().put("textDocument", documentOf(document.path))
        if (withText) {
            document.text.forgetChanges()
            params.putOpt("text", document.text.takeChanges()?.opt("text"))
        }
        server.rpc?.notify("textDocument/didSave", params)
    }

    // Asking

    /** Asks the server of [file] after telling it about all changes. Throws [RpcFailure]. */
    suspend fun ask(file: OpenFile, method: String, params: JSONObject.() -> Unit = {}): Any? {
        val (server, document) = served(file) ?: throw RpcFailure(RpcFailure.GONE, "no server")
        flush(server, document)
        val rpc = server.rpc ?: throw RpcFailure(RpcFailure.GONE, "no server")
        return rpc.request(method, JSONObject().put("textDocument", documentOf(document.path)).apply(params))
    }

    /** Asks about something that came from the server of [file] before. Throws [RpcFailure]. */
    suspend fun ask(file: OpenFile, method: String, item: JSONObject): Any? {
        val rpc = served(file)?.first?.rpc ?: throw RpcFailure(RpcFailure.GONE, "no server")
        return rpc.request(method, item)
    }

    /** The version of the text that the server of [file] has. Null when none knows it. */
    fun told(file: OpenFile): Long? = served(file)?.second?.told

    private fun onRequest(request: RpcRequest) {
        val params = request.params as? JSONObject
        when (request.method) {
            "workspace/configuration" -> {
                val answers = JSONArray()
                repeat(params?.optJSONArray("items")?.length() ?: 0) { answers.put(JSONObject.NULL) }
                request.answer(answers)
            }
            "workspace/applyEdit" -> scope.launch {
                val isApplied = params?.optJSONObject("edit")?.let { onEdit(it) } == true
                request.answer(JSONObject().put("applied", isApplied))
            }
            "workspace/workspaceFolders" ->
                request.answer(JSONArray().put(JSONObject().put("uri", fileUri(root)).put("name", root.name)))
            "client/registerCapability", "client/unregisterCapability", "window/workDoneProgress/create",
            "window/showMessageRequest", "workspace/diagnostic/refresh",
            -> request.answer(null)
            "window/showDocument" -> request.answer(JSONObject().put("success", false))
            else -> request.refuse(RpcFailure.UNKNOWN_METHOD, "Lace does not know ${request.method}")
        }
    }

    // What they find

    private fun onNotification(server: LanguageServer, method: String, params: Any?) {
        if (method != "textDocument/publishDiagnostics" || params !is JSONObject) return
        val path = pathOf(params.optString("uri")) ?: return
        val found = diagnosticsOf(params.optJSONArray("diagnostics"))
        val document = server.documents.values.firstOrNull { it.path == path }
        if (document == null) {
            if (found.isEmpty()) server.found.remove(path) else server.found[path] = found
            return
        }
        val version = (params.opt("version") as? Number)?.toLong()
        document.late = null
        document.lateJob?.cancel()
        if (document.text.version == document.told && (version == null || version == document.told)) {
            show(server, document, found)
        } else {
            document.late = found
            waitForLate(server, document)
        }
    }

    private fun show(server: LanguageServer, document: ServedText, found: List<Diagnostic>) {
        document.late = null
        if (!document.text.showProblems(document.text.version, numbersOf(found))) return
        server.found[document.path] = found
        server.documents.entries.firstOrNull { it.value === document }?.let { onMarked(it.key) }
    }

    /** What was found in each file, where it is now. Files with errors come first. */
    fun problems(): List<Pair<HostPath, List<Diagnostic>>> = servers.values
        .flatMap { server -> server.found.keys.map { it to problems(server, it) } }
        .filter { it.second.isNotEmpty() }
        .sortedWith(compareBy({ (_, list) -> list.minOf { it.severity } }, { (path, _) -> path.text }))

    fun problems(file: OpenFile): List<Diagnostic> = serverFor(file)?.let { problems(it, file.path) }.orEmpty()

    private fun problems(server: LanguageServer, path: HostPath): List<Diagnostic> {
        val found = server.found[path].orEmpty()
        val document = server.documents.values.firstOrNull { it.path == path } ?: return found.sortedBy { it.span.start }
        val now = document.text.problems()
        return (0 until now.size / 5).mapNotNull { index ->
            val at = index * 5
            found.getOrNull(now[at])?.copy(
                span = Span(Point(now[at + 1], now[at + 2]), Point(now[at + 3], now[at + 4])),
            )
        }
    }

    companion object {
        const val AWAY_SECONDS = 300
        private const val IDLE_MS = 5 * 60_000L
        private const val FLUSH_MS = 300L
        private const val LATE_MS = 1_500L
        private const val GOODBYE_MS = 2_000L
        private const val CRASH_WINDOW_MS = 3 * 60_000L
        private const val CRASH_PAUSE_MS = 1_000L
        private const val MAX_CRASHES = 4
        private const val MAX_WORDS = 1_000
    }
}
