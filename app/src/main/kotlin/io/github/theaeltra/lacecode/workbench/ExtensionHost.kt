package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.fileUri
import io.github.theaeltra.lacecode.agent.items
import io.github.theaeltra.lacecode.agent.objects
import io.github.theaeltra.lacecode.agent.text
import io.github.theaeltra.lacecode.agent.visibleProse
import io.github.theaeltra.lacecode.editor.EditorDocument
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.language.KnownServer
import io.github.theaeltra.lacecode.language.Point
import io.github.theaeltra.lacecode.language.RpcFailure
import io.github.theaeltra.lacecode.language.RpcRequest
import io.github.theaeltra.lacecode.language.Severity
import io.github.theaeltra.lacecode.language.Span
import io.github.theaeltra.lacecode.language.pathOf
import io.github.theaeltra.lacecode.language.span
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal enum class ProgramState { Waiting, Starting, Active, Failed }

/** How the program of one extension is doing. [output] names what it printed. */
internal data class Report(val state: ProgramState, val error: String?, val output: String?)

internal data class ProgramCommand(
    val id: String,
    val title: String,
    val category: String?,
    val key: String?,
    val isEnabled: Boolean,
) {
    val label get() = if (category == null) title else "$category: $title"
}

internal data class StatusItem(val id: Int, val text: String, val tooltip: String?, val canClick: Boolean)

internal data class RunningWork(val id: Int, val text: String, val percent: Int?, val canCancel: Boolean)

/** Text that an extension shows behind a line. */
internal data class LineText(val text: String, val color: String?, val isItalic: Boolean)

/** Text without a file, such as the output of an extension. */
internal class ShownText(val title: String, val text: String)

internal class MenuEntry(val title: String, val command: JSONObject)

/** What extensions offer for one thing. */
internal class ShownMenu(val title: String, val entries: List<MenuEntry>)

/** Something that an extension wants to know. It stays until it is answered or taken back. */
internal sealed interface ExtensionQuestion

internal class MessageQuestion(
    val severity: Severity,
    val text: String,
    val actions: List<String>,
    val isModal: Boolean,
) : ExtensionQuestion

internal class PickItem(
    val label: String,
    val description: String?,
    val detail: String?,
    val isPicked: Boolean,
    val isSeparator: Boolean,
)

internal class PickQuestion(val id: Int, params: JSONObject) : ExtensionQuestion {
    var title by mutableStateOf<String?>(null)
        private set
    var placeholder by mutableStateOf<String?>(null)
        private set
    var takesMany by mutableStateOf(false)
        private set
    var isBusy by mutableStateOf(false)
        private set
    var items by mutableStateOf(emptyList<PickItem>())
        private set

    init {
        update(params)
    }

    fun update(params: JSONObject) {
        title = params.text("title")
        placeholder = params.text("placeholder")
        takesMany = params.optBoolean("canPickMany")
        isBusy = params.optBoolean("isBusy")
        items = params.objects("items").map {
            PickItem(
                label = plainLabel(it.text("label").orEmpty()),
                description = it.text("description")?.let(::plainLabel),
                detail = it.text("detail")?.let(::plainLabel),
                isPicked = it.optBoolean("isPicked"),
                isSeparator = it.optBoolean("isSeparator"),
            )
        }
    }
}

internal class InputQuestion(val id: Int, params: JSONObject) : ExtensionQuestion {
    val value = params.text("value").orEmpty()
    var title by mutableStateOf<String?>(null)
        private set
    var prompt by mutableStateOf<String?>(null)
        private set
    var isSecret by mutableStateOf(false)
        private set
    var problem by mutableStateOf<String?>(null)
        private set

    init {
        update(params)
    }

    fun update(params: JSONObject) {
        title = params.text("title")
        prompt = params.text("prompt") ?: params.text("placeholder")
        isSecret = params.optBoolean("isSecret")
        problem = params.text("problem")
    }
}

/** What extensions can do outside their own program. */
internal interface ExtensionScreen {
    /** Returns whether the file is open. */
    suspend fun show(path: HostPath, span: Span?, keep: Boolean): Boolean

    fun select(path: HostPath, span: Span)

    suspend fun save(path: HostPath): Boolean

    fun insertSnippet(path: HostPath, span: Span?, body: String): Boolean

    /** Returns what is wrong, or null. A [value] of null removes the setting. */
    suspend fun changeSetting(key: String, value: Any?, language: String?, isForProject: Boolean): String?

    fun clipboard(): String

    fun putOnClipboard(text: String)

    fun openLink(address: String): Boolean

    fun runInTerminal(id: String, name: String, folder: HostPath?, line: String)

    /** Runs a command of Lace. False when there is none with this name. */
    fun run(command: String): Boolean
}

private val ICON = Regex("""\$\(([a-zA-Z0-9-]+)(~[a-z]+)?\)""")

/** Leaves out the icons that VS Code draws inside of texts. An icon alone is named. */
internal fun plainLabel(text: String): String {
    val plain = ICON.replace(text, "").trim()
    return visibleProse(plain.ifEmpty { ICON.find(text)?.groupValues?.get(1).orEmpty() })
}

/**
 * The program in Termux that runs the extensions of [set] for one project. It joins the language servers as a
 * guest, and everything that is not about a language comes here.
 *
 * Only for the main thread.
 */
internal class ExtensionHost(
    val set: ProgramSet,
    private val scope: CoroutineScope,
    private val servers: LanguageServers,
    private val screen: ExtensionScreen,
    private val notices: Notices,
    private val settings: () -> JSONObject,
    private val isLight: () -> Boolean,
) : ServerGuest {
    override val known = KnownServer(
        name = "Extensions",
        command = listOf("node", set.program.text),
        languages = emptySet(),
        install = "pkg install -y nodejs",
        id = "extensions",
    )

    var reports by mutableStateOf(emptyMap<String, Report>())
        private set
    var commands by mutableStateOf(emptyList<ProgramCommand>())
        private set
    var status by mutableStateOf(emptyList<StatusItem>())
        private set
    val work = mutableStateMapOf<Int, RunningWork>()

    /** By line, for each file. */
    val lines = mutableStateMapOf<HostPath, Map<Int, List<LineText>>>()
    val questions = mutableStateListOf<ExtensionQuestion>()
    var text by mutableStateOf<ShownText?>(null)
    var menu by mutableStateOf<ShownMenu?>(null)
    val trees = ExtensionTrees(scope, ::ask) { method, params ->
        servers.guestServer?.let { servers.notify(it, method, params) }
    }

    val isMissing get() = servers.guestServer?.state == ServerState.Missing

    /** Tells that a file has other texts behind its lines. */
    var onLines: (HostPath) -> Unit = {}

    private val requests = HashMap<ExtensionQuestion, RpcRequest>()
    private val terminals = HashMap<Int, ProgramTerminal>()
    private var path: HostPath? = null
    private var document: EditorDocument? = null
    private var following: Job? = null

    private class ProgramTerminal(val name: String, val folder: HostPath?) {
        /** Typed, but without Enter. */
        val typed = StringBuilder()
    }

    override fun options(): JSONObject = JSONObject()
        .put("extensions", JSONArray(set.folders.map { it.text }))
        .put("storage", set.storage.text)
        .put("settings", settings())
        .put("language", Locale.getDefault().toLanguageTag())
        .put("isLight", isLight())

    override fun onReady() = tellEditor()

    override fun onEnd() = clear()

    fun stop() {
        following?.cancel()
        clear()
    }

    private fun clear() {
        reports = emptyMap()
        commands = emptyList()
        status = emptyList()
        work.clear()
        questions.clear()
        requests.clear()
        terminals.clear()
        trees.clear()
        menu = null
        val marked = lines.keys.toList()
        lines.clear()
        marked.forEach(onLines)
    }

    /** Tells the program which file is shown and what is selected in it, once the cursor rests. */
    fun follow(path: HostPath?, document: EditorDocument?) {
        this.path = path
        this.document = document
        if (following?.isActive == true) return
        following = scope.launch {
            delay(FOLLOWING_MS)
            tellEditor()
        }
    }

    private fun tellEditor() {
        val server = servers.guestServer ?: return
        val document = document
        val path = path?.takeIf { document != null }
        val params = JSONObject().put("uri", path?.let(::fileUri) ?: JSONObject.NULL)
        if (path != null && document != null) {
            val selection = JSONObject()
                .put("anchor", document.pointOf(document.anchor).json())
                .put("active", document.pointOf(document.head).json())
            params.put("selections", JSONArray().put(selection))
        }
        servers.notify(server, "lace/editor", params)
    }

    fun onSettings() {
        val server = servers.guestServer ?: return
        servers.notify(server, "workspace/didChangeConfiguration", JSONObject().put("settings", settings()))
    }

    fun run(command: String, arguments: JSONArray = JSONArray()) = attempt {
        tellEditor()
        ask("workspace/executeCommand", JSONObject().put("command", command).put("arguments", arguments))
    }

    /** Runs a command as the program gave it. */
    fun run(command: JSONObject) =
        run(command.text("command").orEmpty(), command.optJSONArray("arguments") ?: JSONArray())

    /** Shows what extensions offer in one of the menus of VS Code. */
    fun openMenu(menu: String, title: String, path: HostPath? = null, view: String? = null, item: Int? = null) = attempt {
        tellEditor()
        val params = JSONObject().put("menu", menu)
            .putOpt("uri", path?.let(::fileUri))
            .putOpt("view", view)
            .putOpt("item", item)
        val entries = (ask("lace/menu", params) as? JSONArray).items<JSONObject>().map {
            MenuEntry(plainLabel(it.text("title").orEmpty()), it)
        }
        if (entries.isEmpty()) notices.show(Message(R.string.extension_menu_empty)) else this.menu = ShownMenu(title, entries)
    }

    fun click(item: StatusItem) = attempt { ask("lace/clickStatus", JSONObject().put("id", item.id)) }

    /** Starts an extension again that failed. */
    fun retry(id: String) = attempt { ask("lace/activate", JSONObject().put("id", id)) }

    fun showOutput(name: String) = attempt {
        val answer = ask("lace/output", JSONObject().put("name", name)) as? JSONObject
        text = ShownText(name, answer?.text("text").orEmpty())
    }

    fun cancel(work: RunningWork) {
        val server = servers.guestServer ?: return
        servers.notify(server, "lace/cancelProgress", JSONObject().put("id", work.id))
    }

    /** Answers with the chosen button, the chosen indexes, or the text. Null = nothing was chosen. */
    fun answer(question: ExtensionQuestion, answer: Any?) {
        questions -= question
        requests.remove(question)?.answer(answer)
    }

    private suspend fun ask(method: String, params: JSONObject): Any? {
        val server = servers.guestServer ?: throw RpcFailure(0, "the program of the extensions is not running")
        return servers.ask(server, method, params)
    }

    private fun attempt(work: suspend () -> Unit) {
        scope.launch {
            try {
                work()
            } catch (error: RpcFailure) {
                notices.show(Message(R.string.extension_failed, visibleProse(error.message.orEmpty())))
            }
        }
    }

    override fun onNotification(method: String, params: Any?) {
        val params = params as? JSONObject ?: return
        when (method) {
            "lace/extensions" -> reports = params.objects("extensions").associate {
                it.text("id").orEmpty() to Report(
                    state = when (it.text("state")) {
                        "active" -> ProgramState.Active
                        "starting" -> ProgramState.Starting
                        "failed" -> ProgramState.Failed
                        else -> ProgramState.Waiting
                    },
                    error = it.text("error")?.let(::visibleProse),
                    output = it.text("output"),
                )
            }
            "lace/commands" -> commands = params.objects("commands").mapNotNull {
                ProgramCommand(
                    id = it.text("command") ?: return@mapNotNull null,
                    title = plainLabel(it.text("title") ?: return@mapNotNull null),
                    category = it.text("category")?.let(::plainLabel),
                    key = it.text("key"),
                    isEnabled = it.optBoolean("isEnabled", true),
                )
            }.distinctBy { it.id }
            "lace/status" -> status = params.objects("items").map {
                StatusItem(
                    id = it.optInt("id"),
                    text = plainLabel(it.text("text").orEmpty().replace('\n', ' ')),
                    tooltip = it.text("tooltip")?.let(::visibleProse),
                    canClick = it.optBoolean("canClick"),
                )
            }
            "lace/decorations" -> {
                val path = pathOf(params.text("uri").orEmpty()) ?: return
                lines[path] = params.objects("items").groupBy({ it.optInt("line") }) {
                    LineText(
                        text = visibleProse(it.text("text").orEmpty().replace('\n', ' ')),
                        color = it.text("color"),
                        isItalic = it.optBoolean("isItalic"),
                    )
                }
                onLines(path)
            }
            "lace/trees" -> trees.onViews(params)
            "lace/treeChanged" -> trees.onChanged(params)
            "lace/progress" -> onWork(params)
            "lace/showOutput" -> showOutput(params.text("name").orEmpty())
            "lace/terminal" -> onTerminal(params)
            "lace/select" -> {
                val path = pathOf(params.text("uri").orEmpty()) ?: return
                val selection = params.objects("selections").firstOrNull() ?: return
                screen.select(path, Span(selection.point("anchor"), selection.point("active")))
            }
            "lace/closeQuestion" -> find(params.optInt("id"))?.let {
                questions -= it
                requests.remove(it)?.answer(null)
            }
            "lace/updateQuestion" -> when (val question = find(params.optInt("id"))) {
                is PickQuestion -> question.update(params)
                is InputQuestion -> question.update(params)
                else -> Unit
            }
            "window/showMessage" ->
                notices.show(Message(R.string.extension_says, visibleProse(params.text("message").orEmpty())))
        }
    }

    private fun find(id: Int) = questions.firstOrNull {
        when (it) {
            is PickQuestion -> it.id == id
            is InputQuestion -> it.id == id
            is MessageQuestion -> false
        }
    }

    private fun onWork(params: JSONObject) {
        val id = params.optInt("id")
        if (params.optBoolean("isDone")) {
            work -= id
            return
        }
        val parts = listOfNotNull(params.text("title"), params.text("message")).filter { it.isNotBlank() }
        work[id] = RunningWork(
            id = id,
            text = plainLabel(parts.joinToString(": ")),
            percent = params.optInt("percent", -1).takeIf { it >= 0 },
            canCancel = params.optBoolean("canCancel"),
        )
    }

    private fun onTerminal(params: JSONObject) {
        val id = params.optInt("id")
        when (params.text("event")) {
            "open" -> {
                val name = visibleProse(params.text("name") ?: "Terminal")
                val terminal = ProgramTerminal(name, params.text("cwd")?.let(::HostPath))
                terminals[id] = terminal
                val program = params.optJSONArray("program").items<String>()
                if (program.isNotEmpty()) run(id, terminal, program.joinToString(" ", transform = ::quote))
            }
            "text" -> {
                val terminal = terminals[id] ?: return
                terminal.typed.append(params.text("text").orEmpty().replace("\r\n", "\r").replace('\n', '\r'))
                val whole = terminal.typed.lastIndexOf("\r")
                if (whole < 0) return
                val entered = terminal.typed.substring(0, whole).split('\r').filter { it.isNotBlank() }
                terminal.typed.delete(0, whole + 1)
                if (entered.isNotEmpty()) run(id, terminal, entered.joinToString("; "))
            }
            "close" -> terminals -= id
        }
    }

    private fun run(id: Int, terminal: ProgramTerminal, line: String) =
        screen.runInTerminal(id.toString(), terminal.name, terminal.folder, line)

    override fun onRequest(request: RpcRequest): Boolean {
        val params = request.params as? JSONObject ?: JSONObject()
        when (request.method) {
            "window/showMessageRequest" -> question(
                request,
                MessageQuestion(
                    severity = when (params.optInt("type")) {
                        1 -> Severity.Error
                        2 -> Severity.Warning
                        else -> Severity.Information
                    },
                    text = visibleProse(params.text("message").orEmpty()),
                    actions = params.objects("actions").mapNotNull { it.text("title") },
                    isModal = params.optBoolean("isModal"),
                ),
            )
            "lace/pick" -> question(request, PickQuestion(params.optInt("id"), params))
            "lace/input" -> question(request, InputQuestion(params.optInt("id"), params))
            "lace/clipboard" -> {
                val text = params.text("text")
                if (text != null) screen.putOnClipboard(text)
                request.answer(JSONObject().put("text", text ?: screen.clipboard()))
            }
            "lace/openLink" -> request.answer(screen.openLink(params.text("uri").orEmpty()))
            "lace/command" -> return onCommand(request, params)
            "lace/insertSnippet" -> request.answer(
                pathOf(params.text("uri").orEmpty())?.let { path ->
                    screen.insertSnippet(path, params.span("range"), params.text("snippet").orEmpty())
                } ?: false,
            )
            "lace/save" -> scope.launch {
                request.answer(pathOf(params.text("uri").orEmpty())?.let { screen.save(it) } ?: false)
            }
            "lace/setting" -> scope.launch {
                val problem = screen.changeSetting(
                    key = params.text("key").orEmpty(),
                    value = params.opt("value").takeUnless { it == JSONObject.NULL || params.optBoolean("isRemoved") },
                    language = params.text("language"),
                    isForProject = params.text("target") == "project",
                )
                if (problem == null) request.answer(null) else request.refuse(FAILED, problem)
            }
            "lace/show" -> scope.launch { show(request, params) }
            else -> return false
        }
        return true
    }

    private fun question(request: RpcRequest, question: ExtensionQuestion) {
        requests[question] = request
        questions += question
    }

    private fun onCommand(request: RpcRequest, params: JSONObject): Boolean {
        val command = params.text("command").orEmpty()
        val first = params.optJSONArray("arguments")?.opt(0)
        when {
            command == "vscode.open" && first is String && pathOf(first) != null ->
                scope.launch { show(request, JSONObject().put("uri", first)) }
            command == "vscode.open" && first is String -> request.answer(screen.openLink(first))
            screen.run(command) -> request.answer(null)
            else -> return false
        }
        return true
    }

    private suspend fun show(request: RpcRequest, params: JSONObject) {
        val uri = params.text("uri").orEmpty()
        val content = params.text("text")
        if (content != null) {
            text = ShownText(visibleProse(uri.substringAfterLast('/').substringBefore('?').ifEmpty { uri }), content)
            request.answer(null)
            return
        }
        val path = pathOf(uri)
        val isOpen = path != null && screen.show(path, params.span("range"), keep = params.opt("isPreview") == false)
        if (isOpen) {
            // The extension goes on with the editor that it asked for.
            tellEditor()
            request.answer(null)
        } else {
            request.refuse(FAILED, "$uri could not be opened")
        }
    }

    private companion object {
        const val FOLLOWING_MS = 50L
        const val FAILED = -32000
    }
}

private fun JSONObject.point(name: String): Point {
    val point = optJSONObject(name)
    return Point(point?.optInt("line") ?: 0, point?.optInt("character") ?: 0)
}
