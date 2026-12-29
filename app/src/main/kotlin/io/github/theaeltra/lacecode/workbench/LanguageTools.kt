package io.github.theaeltra.lacecode.workbench

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.fileUri
import io.github.theaeltra.lacecode.editor.EditorDocument
import io.github.theaeltra.lacecode.editor.EditorView
import io.github.theaeltra.lacecode.extension.isWord
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.language.Diagnostic
import io.github.theaeltra.lacecode.language.Fix
import io.github.theaeltra.lacecode.language.Place as CodePlace
import io.github.theaeltra.lacecode.language.Point
import io.github.theaeltra.lacecode.language.RpcFailure
import io.github.theaeltra.lacecode.language.Span
import io.github.theaeltra.lacecode.language.fixOf
import io.github.theaeltra.lacecode.language.fixesOf
import io.github.theaeltra.lacecode.language.infoOf
import io.github.theaeltra.lacecode.language.placesOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** A place in a file with the text of its line. */
internal class FoundPlace(val path: HostPath, val line: Int, val column: Int, val text: String)

/** Asks for a new name for what is at [point]. */
internal class Renaming(val file: OpenFile, val point: Point, val version: Long, old: String) {
    var name by mutableStateOf(TextFieldValue(old, TextRange(0, old.length)))
}

/** What a user can ask a language server about the place of the cursor. Only for the main thread. */
internal class LanguageTools(
    private val scope: CoroutineScope,
    private val view: () -> EditorView?,
    private val file: () -> OpenFile?,
    private val project: () -> Project?,
    private val notices: Notices,
    private val insertsSpaces: () -> Boolean,
    private val openAt: (path: HostPath, line: Int, column: Int) -> Unit,
) {
    /** Markdown about the place of the cursor. */
    var info by mutableStateOf<String?>(null)
    var places by mutableStateOf<List<FoundPlace>?>(null)
    var fixes by mutableStateOf<List<Fix>?>(null)
    private var fixers = emptyList<Pair<Fix, LanguageServer>>()
    var renaming by mutableStateOf<Renaming?>(null)
    var isProblemsOpen by mutableStateOf(false)

    /** The worst problem at the cursor. */
    var problem by mutableStateOf<Diagnostic?>(null)
        private set
    private var fixedFile: OpenFile? = null
    private var job: Job? = null

    private class Asking(val servers: LanguageServers, val file: OpenFile, val document: EditorDocument)

    private fun asking(): Asking? {
        val file = file() ?: return null
        val document = view()?.document?.takeIf { it === file.text } ?: return null
        return Asking(project()?.servers ?: return null, file, document)
    }

    fun can(provider: String): Boolean {
        val file = file() ?: return false
        return project()?.servers?.abilities(file, provider) != null
    }

    /** After the cursor moved or a server said something new. */
    fun follow() {
        val asking = asking()
        problem = asking?.let { at -> problemsAt(at).minByOrNull { it.severity } }
        view()?.languageItems = buildSet {
            if (can("definitionProvider")) add(R.id.go_to_definition)
            if (can("hoverProvider") || problem != null) add(R.id.show_info)
            if (can("codeActionProvider")) add(R.id.quick_fix)
        }
    }

    private fun problemsAt(asking: Asking): List<Diagnostic> {
        val from = asking.document.pointOf(asking.document.selectionStart)
        val to = asking.document.pointOf(asking.document.selectionEnd)
        return asking.servers.problems(asking.file).filter { it.span.start <= to && it.span.end >= from }
    }

    fun close() {
        job?.cancel()
        info = null
        places = null
        fixes = null
        renaming = null
        isProblemsOpen = false
        problem = null
        fixedFile = null
    }

    /** Runs one question at a time. The last one counts. */
    private fun ask(provider: String?, work: suspend (Asking) -> Unit) {
        job?.cancel()
        val asking = asking() ?: return
        if (provider != null && !can(provider)) {
            val server = asking.servers.serverFor(asking.file)
            val isComing = server?.state == ServerState.Starting
            notices.show(Message(if (isComing) R.string.server_is_starting else R.string.server_cannot))
            return
        }
        job = scope.launch {
            try {
                work(asking)
            } catch (error: RpcFailure) {
                if (error.code != RpcFailure.GONE) {
                    notices.show(Message(R.string.server_says, error.message.orEmpty().take(MAX_WORDS)))
                }
            }
        }
    }

    private fun JSONObject.at(point: Point): JSONObject = put("position", point.json())

    private val Asking.point get() = document.pointOf(document.head)

    fun showInfo() = ask(null) { asking ->
        val found = problemsAt(asking).joinToString("\n\n") { problem ->
            val source = listOfNotNull(problem.source, problem.code).joinToString(" ")
            "```\n${problem.message}\n```" + if (source.isEmpty()) "" else "\n\n$source"
        }
        val point = asking.point
        val hover = if (can("hoverProvider")) {
            infoOf(asking.servers.ask(asking.file, "textDocument/hover") { at(point) })
        } else {
            ""
        }
        val all = listOf(found, hover).filter { it.isNotEmpty() }.joinToString("\n\n---\n\n")
        if (all.isEmpty()) notices.show(Message(R.string.no_info)) else info = all
    }

    fun goToDefinition() = ask("definitionProvider") { asking ->
        val point = asking.point
        val found = placesOf(asking.servers.ask(asking.file, "textDocument/definition") { at(point) })
        val only = found.singleOrNull()
        when {
            found.isEmpty() -> notices.show(Message(R.string.no_definition))
            only == null -> places = withLines(found)
            // Already there, so the question is who uses it.
            only.path == asking.file.path && point in only.span && can("referencesProvider") ->
                references(asking, point)
            else -> go(only)
        }
    }

    fun goToReferences() = ask("referencesProvider") { references(it, it.point) }

    private suspend fun references(asking: Asking, point: Point) {
        val result = asking.servers.ask(asking.file, "textDocument/references") {
            at(point).put("context", JSONObject().put("includeDeclaration", true))
        }
        val found = placesOf(result)
        if (found.isEmpty()) notices.show(Message(R.string.no_references)) else places = withLines(found)
    }

    private fun go(place: CodePlace) = openAt(place.path, place.span.start.line + 1, place.span.start.character + 1)

    fun go(place: FoundPlace) {
        places = null
        openAt(place.path, place.line, place.column)
    }

    fun go(path: HostPath, problem: Diagnostic) {
        isProblemsOpen = false
        openAt(path, problem.span.start.line + 1, problem.span.start.character + 1)
    }

    private suspend fun withLines(found: List<CodePlace>): List<FoundPlace> {
        val project = project() ?: return emptyList()
        return found.groupBy { it.path }.entries.flatMapIndexed { index, (path, places) ->
            val bytes = if (index < MAX_READ) textOf(project, path) else null
            withContext(Dispatchers.Default) {
                val lines = bytes?.decodeToString()?.lines().orEmpty()
                places.sortedBy { it.span.start }.map {
                    val start = it.span.start
                    FoundPlace(path, start.line + 1, start.character + 1, lines.getOrNull(start.line).orEmpty().trim().take(200))
                }
            }
        }
    }

    private suspend fun textOf(project: Project, path: HostPath): ByteArray? {
        project.editors.open.firstOrNull { it.path == path }?.text?.snapshot()?.let { return it.bytes }
        return try {
            project.files.read(path, MAX_FILE).bytes
        } catch (_: HostException) {
            null
        }
    }

    fun startRename() = ask("renameProvider") { asking ->
        val document = asking.document
        val point = asking.point
        val version = document.version
        var name = document.textBefore(MAX_NAME).takeLastWhile(::isWord) + document.textAfter(MAX_NAME).takeWhile(::isWord)
        if (asking.servers.abilities(asking.file, "renameProvider")?.preparesRename == true) {
            val answer = asking.servers.ask(asking.file, "textDocument/prepareRename") { at(point) } as? JSONObject
            if (answer == null) name = "" else (answer.opt("placeholder") as? String)?.let { name = it }
        }
        if (name.isEmpty()) {
            notices.show(Message(R.string.cannot_rename))
        } else if (document.version == version) {
            renaming = Renaming(asking.file, point, version, name)
        }
    }

    fun rename(renaming: Renaming) {
        this.renaming = null
        val name = renaming.name.text.trim()
        if (name.isEmpty()) return
        ask("renameProvider") { asking ->
            if (asking.file !== renaming.file || asking.document.version != renaming.version) return@ask
            val edit = asking.servers.ask(asking.file, "textDocument/rename") { at(renaming.point).put("newName", name) }
            if (edit is JSONObject) change(edit) else notices.show(Message(R.string.cannot_rename))
        }
    }

    /** The server is asked for edits first. Making them must not stop halfway. */
    private fun change(edit: JSONObject) {
        val project = project() ?: return
        scope.launch { project.edits.apply(edit) }
    }

    fun format() = ask("documentFormattingProvider") { asking ->
        val usesTabs = usesTabs(asking.document) ?: !insertsSpaces()
        val options = JSONObject()
            .put("tabSize", asking.document.indentWidth)
            .put("insertSpaces", !usesTabs)
            .put("trimTrailingWhitespace", true)
        val edits = asking.servers.ask(asking.file, "textDocument/formatting") { put("options", options) }
        if (edits is JSONArray) change(JSONObject().put("changes", JSONObject().put(fileUri(asking.file.path), edits)))
    }

    /** Null when no line says it. */
    private suspend fun usesTabs(document: EditorDocument): Boolean? {
        val bytes = document.snapshot()?.bytes ?: return null
        return withContext(Dispatchers.Default) {
            val firsts = bytes.decodeToString().lineSequence().mapNotNull { it.firstOrNull() }
            val (tabs, blanks) = firsts.filter { it == '\t' || it == ' ' }.partition { it == '\t' }
            if (tabs.isEmpty() && blanks.isEmpty()) null else tabs.size > blanks.size
        }
    }

    fun showFixes() = ask("codeActionProvider") { asking ->
        val document = asking.document
        val span = Span(document.pointOf(document.selectionStart), document.pointOf(document.selectionEnd))
        val diagnostics = JSONArray()
        // The text may have moved since the server found them.
        for (it in problemsAt(asking)) diagnostics.put(JSONObject(it.raw.toString()).put("range", it.span.json()))
        val answers = asking.servers.askAll(asking.file, "textDocument/codeAction") {
            put("range", span.json())
            put("context", JSONObject().put("diagnostics", diagnostics).put("triggerKind", 1))
        }
        val found = answers.flatMap { (server, result) -> fixesOf(result).map { it to server } }
        fixers = found
        fixedFile = asking.file
        if (found.isEmpty()) {
            notices.show(Message(R.string.no_fixes))
        } else {
            fixes = found.map { it.first }.sortedByDescending { it.isPreferred }
        }
    }

    fun use(fix: Fix) {
        fixes = null
        ask(null) { asking ->
            if (asking.file !== fixedFile) return@ask
            val servers = asking.servers
            val server = fixers.firstOrNull { it.first === fix }?.second ?: return@ask
            val needsMore =
                fix.edit == null && servers.abilitiesOf(server, asking.file)?.resolvesFixes == true && fix.raw.has("data")
            val whole = if (needsMore) {
                (servers.ask(server, "codeAction/resolve", fix.raw) as? JSONObject)?.let(::fixOf) ?: fix
            } else {
                fix
            }
            val project = project() ?: return@ask
            if (whole.edit != null && !project.edits.apply(whole.edit)) return@ask
            val command = whole.command ?: return@ask
            // The server answers with a request to change files.
            val params = JSONObject().put("command", command.optString("command"))
            servers.ask(server, "workspace/executeCommand", params.putOpt("arguments", command.opt("arguments")))
        }
    }

    fun onMenuItem(id: Int) {
        when (id) {
            R.id.go_to_definition -> goToDefinition()
            R.id.show_info -> showInfo()
            R.id.quick_fix -> showFixes()
        }
    }

    private companion object {
        const val MAX_WORDS = 400
        const val MAX_NAME = 100
        const val MAX_READ = 50
        const val MAX_FILE = 2L * 1024 * 1024
    }
}

@StringRes
internal fun nameOf(state: ServerState) = when (state) {
    ServerState.Stopped, ServerState.Resting -> R.string.server_stopped
    ServerState.Starting -> R.string.server_starting
    ServerState.Ready -> R.string.server_ready
    ServerState.Missing -> R.string.server_missing
    ServerState.Failed -> R.string.server_failed
}
