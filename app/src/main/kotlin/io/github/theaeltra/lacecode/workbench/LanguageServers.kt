package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.BuildConfig
import io.github.theaeltra.lacecode.agent.fileUri
import io.github.theaeltra.lacecode.agent.items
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal enum class ServerState { Stopped, Starting, Ready, Resting, Missing, Failed }

/** A way to format a file, for the user to choose from. */
internal data class Formatter(val id: String, val name: String)

/**
 * A server that wants every open text, and that talks about more than
 * languages. It answers for each file what it can do there.
 */
internal interface ServerGuest {
    val known: KnownServer

    /** The `initializationOptions` for this start. */
    fun options(): JSONObject?

    fun onReady()

    fun onEnd()

    fun onNotification(method: String, params: Any?)

    /** False when this is not a request that it answers. */
    fun onRequest(request: RpcRequest): Boolean
}

internal class LanguageServer(val known: KnownServer, val guest: ServerGuest? = null) {
    var state by mutableStateOf(ServerState.Stopped)

    /** Why it failed, in its own words. */
    var problem by mutableStateOf<String?>(null)

    /** What it found in each file. The places are those of the text it knew. */
    val found = mutableStateMapOf<HostPath, List<Diagnostic>>()

    /** What a guest can do in each file. */
    val abilitiesByFile = mutableStateMapOf<HostPath, Abilities>()
    val formattersByFile = mutableStateMapOf<HostPath, List<Formatter>>()

    var abilities: Abilities? = null
    var rpc: Rpc? = null
    var job: Job? = null
    var idle: Job? = null
    val ends = ArrayDeque<TimeSource.Monotonic.ValueTimeMark>()
}

/**
 * An open text that servers know. A text has one list of changes and one set
 * of marks, so all its servers are told at the same time and share the marks.
 */
internal class ServedText(val path: HostPath, val text: EditedText) {
    val servers = mutableListOf<LanguageServer>()

    /** The version of the text that the servers have. */
    var told = -1L
    var flush: Job? = null

    /** What the marks in the text stand for, by their index. */
    var shown = emptyList<Pair<LanguageServer, Diagnostic>>()

    /** Came for a text that had changed already. */
    val late = HashMap<LanguageServer, List<Diagnostic>>()
    var lateJob: Job? = null

    /** The marks where they are now, from the top down. */
    fun marks(): List<Pair<LanguageServer, Diagnostic>> {
        val now = text.problems()
        return (0 until now.size / 5).mapNotNull { index ->
            val at = index * 5
            val (server, diagnostic) = shown.getOrNull(now[at]) ?: return@mapNotNull null
            val span = Span(Point(now[at + 1], now[at + 2]), Point(now[at + 3], now[at + 4]))
            server to diagnostic.copy(span = span)
        }
    }

    /** False when the text does not take the marks. */
    fun show(marks: List<Pair<LanguageServer, Diagnostic>>): Boolean {
        if (!text.showProblems(text.version, numbersOf(marks.map { it.second }))) return false
        shown = marks
        return true
    }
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
    /** Connected and trusted. */
    private val isAllowed: () -> Boolean,
    private val processOfHost: () -> Long?,
    private val languageOf: (fileName: String) -> String?,
    /** The first of these paths below the global Node packages that is there. */
    private val findPackage: suspend (List<String>) -> HostPath? = { null },
    /** Whether the user wants the language servers that Lace knows. */
    private val usesKnown: () -> Boolean = { true },
) {
    private val servers = mutableStateMapOf<String, LanguageServer>()
    private val texts = HashMap<OpenFile, ServedText>()

    /** Runs next to the language servers. [update] has to be called after a change. */
    var guest: ServerGuest? = null

    val guestServer: LanguageServer? get() = servers.values.firstOrNull { it.guest != null }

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
        val guest = guest
        guestServer?.takeIf { it.guest !== guest }?.let { old ->
            servers.remove(old.known.id)
            stop(old)
        }
        for ((file, document) in texts.toList()) {
            val isSame = file in editors.open && file.path == document.path && file.text === document.text
            for (server in document.servers.toList()) {
                if (!isSame || !serves(server, file)) forget(server, file, document)
            }
        }
        if (guest != null) run(servers.getOrPut(guest.known.id) { LanguageServer(guest.known, guest) })
        for (file in editors.open) {
            if (file.text == null) continue
            val known = knownFor(file) ?: continue
            run(servers.getOrPut(known.id) { LanguageServer(known) })
        }
        for (server in servers.values.toList()) {
            if (server.guest != null) continue
            val isNeeded = editors.open.any { knownFor(it) === server.known }
            if (isNeeded) {
                server.idle?.cancel()
                server.idle = null
            } else if (!usesKnown()) {
                servers.remove(server.known.id)
                stop(server)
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

    /** Starts [server], or tells it about the files it does not know yet. */
    private fun run(server: LanguageServer) {
        when (server.state) {
            ServerState.Stopped, ServerState.Resting -> start(server)
            ServerState.Ready -> for (file in editors.open) {
                val isKnown = texts[file]?.servers?.contains(server) == true
                if (file.text != null && serves(server, file) && !isKnown) introduce(server, file)
            }
            else -> Unit
        }
    }

    private fun knownFor(file: OpenFile) = if (usesKnown()) knownServer(languageOf(file.path.name)) else null

    private fun serves(server: LanguageServer, file: OpenFile) = server.guest != null || knownFor(file) === server.known

    /** The language server of [file], whatever its state is. */
    fun serverFor(file: OpenFile): LanguageServer? = knownFor(file)?.let { servers[it.id] }

    /** The servers that know the text of [file]. The language server comes first. */
    private fun serversOf(file: OpenFile): List<LanguageServer> =
        served(file)?.servers.orEmpty().sortedBy { it.guest != null }

    fun abilitiesOf(server: LanguageServer, file: OpenFile): Abilities? =
        if (server.guest == null) server.abilities else server.abilitiesByFile[file.path]

    private fun serverWith(file: OpenFile, provider: String?): LanguageServer? = serversOf(file).firstOrNull {
        if (provider == null) abilitiesOf(it, file) != null else abilitiesOf(it, file)?.has(provider) == true
    }

    /**
     * What the server that answers requests of [provider] can do, such as
     * `hoverProvider`. Null until a server knows the text of [file].
     */
    fun abilities(file: OpenFile, provider: String? = null): Abilities? =
        serverWith(file, provider)?.let { abilitiesOf(it, file) }

    fun formatters(file: OpenFile): List<Formatter> = serversOf(file).flatMap { server ->
        when {
            server.guest != null -> server.formattersByFile[file.path].orEmpty()
            server.abilities?.has("documentFormattingProvider") == true ->
                listOf(Formatter(server.known.id, server.known.name))
            else -> emptyList()
        }
    }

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
                onRequest = { onRequest(server, it) },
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
            .putOpt("initializationOptions", server.guest?.options() ?: server.known.options())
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
        server.guest?.onReady()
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
        if (server.rpc != null) server.guest?.onEnd()
        server.rpc = null
        server.abilities = null
        for ((file, document) in texts.toList()) if (server in document.servers) leave(server, file, document)
        server.found.clear()
        server.abilitiesByFile.clear()
        server.formattersByFile.clear()
    }

    // What they know

    private fun introduce(server: LanguageServer, file: OpenFile) {
        val rpc = server.rpc ?: return
        val text = file.text ?: return
        val document = texts.getOrPut(file) { ServedText(file.path, text) }
        // The others get their changes before the list of changes starts again.
        flush(document)
        val whole = wholeOf(document) ?: return
        document.servers += server
        val item = documentOf(file.path)
            .put("languageId", languageOf(file.path.name) ?: "plaintext")
            .put("version", document.told)
            .put("text", whole)
        rpc.notify("textDocument/didOpen", JSONObject().put("textDocument", item))
        onMarked(file)
    }

    /** The text as it is now. From here on its changes are collected. */
    private fun wholeOf(document: ServedText): String? {
        document.text.forgetChanges()
        val whole = document.text.takeChanges() ?: return null
        document.told = whole.getLong("version")
        return whole.getString("text")
    }

    private fun forget(server: LanguageServer, file: OpenFile, document: ServedText) {
        server.rpc?.notify("textDocument/didClose", JSONObject().put("textDocument", documentOf(document.path)))
        leave(server, file, document)
        server.found.remove(document.path)
        server.abilitiesByFile.remove(document.path)
        server.formattersByFile.remove(document.path)
    }

    private fun leave(server: LanguageServer, file: OpenFile, document: ServedText) {
        document.servers.remove(server)
        document.late.remove(server)
        document.show(document.marks().filter { it.first !== server })
        if (document.servers.isEmpty()) {
            texts.remove(file)
            document.flush?.cancel()
            document.lateJob?.cancel()
            document.text.forgetChanges()
        }
        if (file in editors.open) onMarked(file)
    }

    private fun served(file: OpenFile): ServedText? =
        texts[file]?.takeIf { it.text === file.text && it.servers.isNotEmpty() }

    /** After every change of the text or the selection. */
    fun onEdited(file: OpenFile) {
        val document = served(file) ?: return
        if (document.text.version == document.told) return
        document.flush?.cancel()
        document.flush = scope.launch {
            delay(FLUSH_MS)
            flush(document)
        }
    }

    /** Tells the servers about everything that was typed. */
    private fun flush(document: ServedText) {
        if (document.servers.isEmpty() || document.text.version == document.told) return
        val changes = document.text.takeChanges() ?: return
        document.told = changes.getLong("version")
        val wanting = document.servers.filter { it.abilities?.wantsChanges == true }
        val parts = changes.optJSONArray("changes")
        val whole = lazy { changes.opt("text") ?: wholeOf(document) }
        for (server in wanting) {
            val list = parts.takeUnless { server.abilities?.sendsWholeText == true }
                ?: JSONArray().put(JSONObject().put("text", whole.value))
            val item = documentOf(document.path).put("version", document.told)
            server.rpc?.notify("textDocument/didChange", JSONObject().put("textDocument", item).put("contentChanges", list))
        }
        waitForLate(document)
    }

    /** Some servers stay silent when a change makes no difference. Then what they said before is still right. */
    private fun waitForLate(document: ServedText) {
        document.lateJob?.cancel()
        if (document.late.isEmpty()) return
        document.lateJob = scope.launch {
            delay(LATE_MS)
            if (document.text.version != document.told) return@launch
            for ((server, found) in document.late.toList()) show(server, document, found)
        }
    }

    fun onSaved(file: OpenFile) {
        val document = served(file) ?: return
        flush(document)
        for (server in document.servers) {
            val withText = server.abilities?.savesWithText ?: continue
            val params = JSONObject().put("textDocument", documentOf(document.path))
            if (withText) params.putOpt("text", wholeOf(document))
            server.rpc?.notify("textDocument/didSave", params)
        }
    }

    // Asking

    /** Asks the server of [file] that can answer, after telling it about all changes. Throws [RpcFailure]. */
    suspend fun ask(file: OpenFile, method: String, params: JSONObject.() -> Unit = {}): Any? {
        val server = serverWith(file, PROVIDERS[method]) ?: throw RpcFailure(RpcFailure.GONE, "no server")
        return ask(server, file, method, params)
    }

    suspend fun ask(server: LanguageServer, file: OpenFile, method: String, params: JSONObject.() -> Unit = {}): Any? {
        served(file)?.let(::flush)
        return ask(server, method, JSONObject().put("textDocument", documentOf(file.path)).apply(params))
    }

    /** Asks about something that came from the server of [file] before. Throws [RpcFailure]. */
    suspend fun ask(file: OpenFile, method: String, item: JSONObject): Any? {
        val server = serverWith(file, PROVIDERS[method]) ?: throw RpcFailure(RpcFailure.GONE, "no server")
        return ask(server, method, item)
    }

    /** Asks [server] about something that is not a file. Throws [RpcFailure]. */
    suspend fun ask(server: LanguageServer, method: String, item: JSONObject?): Any? {
        val rpc = server.rpc ?: throw RpcFailure(RpcFailure.GONE, "no server")
        flushAll()
        return rpc.request(method, item)
    }

    /** The answers of every server that can answer. Throws [RpcFailure] when none of them did. */
    suspend fun askAll(
        file: OpenFile,
        method: String,
        params: JSONObject.() -> Unit = {},
    ): List<Pair<LanguageServer, Any?>> {
        val provider = PROVIDERS.getValue(method)
        val asked = serversOf(file).filter { abilitiesOf(it, file)?.has(provider) == true }
        if (asked.isEmpty()) throw RpcFailure(RpcFailure.GONE, "no server")
        val answers = coroutineScope {
            asked.map { server ->
                async {
                    try {
                        Result.success(server to ask(server, file, method, params))
                    } catch (error: RpcFailure) {
                        Result.failure(error)
                    }
                }
            }.awaitAll()
        }
        return answers.mapNotNull { it.getOrNull() }.ifEmpty { throw answers.first().exceptionOrNull()!! }
    }

    /** Tells [server] something. Nothing happens unless it runs. */
    fun notify(server: LanguageServer, method: String, params: JSONObject) {
        if (server.state == ServerState.Ready) server.rpc?.notify(method, params)
    }

    private fun flushAll() = texts.values.toList().forEach(::flush)

    /** The version of the text that the servers of [file] have. Null when none knows it. */
    fun told(file: OpenFile): Long? = served(file)?.told

    private fun onRequest(server: LanguageServer, request: RpcRequest) {
        if (server.guest?.onRequest(request) == true) return
        val params = request.params as? JSONObject
        when (request.method) {
            "workspace/configuration" -> {
                val answers = JSONArray()
                repeat(params?.optJSONArray("items")?.length() ?: 0) { answers.put(JSONObject.NULL) }
                request.answer(answers)
            }
            "workspace/applyEdit" -> scope.launch {
                val isApplied = params?.optJSONObject("edit")?.let { onEdit(it) } == true
                // Whoever asked for the edit goes on with the text as it is now.
                flushAll()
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
        when {
            method == "textDocument/publishDiagnostics" && params is JSONObject -> onFound(server, params)
            method == "lace/abilities" && params is JSONObject && server.guest != null -> onAbilities(server, params)
            else -> server.guest?.onNotification(method, params)
        }
    }

    private fun onAbilities(server: LanguageServer, params: JSONObject) {
        val path = pathOf(params.optString("uri")) ?: return
        server.abilitiesByFile[path] = Abilities(params.optJSONObject("capabilities") ?: JSONObject())
        server.formattersByFile[path] = params.optJSONArray("formatters").items<JSONObject>()
            .map { Formatter(it.optString("id"), it.optString("name")) }
        texts.entries.firstOrNull { it.value.path == path }?.let { onMarked(it.key) }
    }

    private fun onFound(server: LanguageServer, params: JSONObject) {
        val path = pathOf(params.optString("uri")) ?: return
        val found = diagnosticsOf(params.optJSONArray("diagnostics"))
        val document = documentAt(server, path)
        if (document == null) {
            if (found.isEmpty()) server.found.remove(path) else server.found[path] = found
            return
        }
        val version = (params.opt("version") as? Number)?.toLong()
        document.late.remove(server)
        if (document.text.version == document.told && (version == null || version == document.told)) {
            show(server, document, found)
        } else {
            document.late[server] = found
            waitForLate(document)
        }
    }

    private fun documentAt(server: LanguageServer, path: HostPath) =
        texts.values.firstOrNull { it.path == path && server in it.servers }

    private fun show(server: LanguageServer, document: ServedText, found: List<Diagnostic>) {
        document.late.remove(server)
        // The marks of the others moved with the text, so they stay where they are now.
        val others = document.marks().filter { it.first !== server }
        if (!document.show(others + found.map { server to it })) return
        server.found[document.path] = found
        texts.entries.firstOrNull { it.value === document }?.let { onMarked(it.key) }
    }

    /** What was found in each file, where it is now. Files with errors come first. */
    fun problems(): List<Pair<HostPath, List<Diagnostic>>> = servers.values
        .flatMap { it.found.keys }
        .distinct()
        .map { path -> path to servers.values.flatMap { problems(it, path) }.sortedBy { it.span.start } }
        .filter { it.second.isNotEmpty() }
        .sortedWith(compareBy({ (_, list) -> list.minOf { it.severity } }, { (path, _) -> path.text }))

    fun problems(file: OpenFile): List<Diagnostic> = served(file)?.marks().orEmpty().map { it.second }

    private fun problems(server: LanguageServer, path: HostPath): List<Diagnostic> {
        val document = documentAt(server, path) ?: return server.found[path].orEmpty()
        return document.marks().filter { it.first === server }.map { it.second }
    }

    companion object {
        /** What a server must be able to do to answer a request. */
        private val PROVIDERS = mapOf(
            "textDocument/completion" to "completionProvider",
            "completionItem/resolve" to "completionProvider",
            "textDocument/signatureHelp" to "signatureHelpProvider",
            "textDocument/hover" to "hoverProvider",
            "textDocument/definition" to "definitionProvider",
            "textDocument/references" to "referencesProvider",
            "textDocument/prepareRename" to "renameProvider",
            "textDocument/rename" to "renameProvider",
            "textDocument/formatting" to "documentFormattingProvider",
            "textDocument/codeAction" to "codeActionProvider",
        )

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
