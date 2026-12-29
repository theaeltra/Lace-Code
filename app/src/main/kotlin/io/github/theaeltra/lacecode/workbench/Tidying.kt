package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.editor.EditorDocument
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.language.Point
import io.github.theaeltra.lacecode.language.RpcFailure
import io.github.theaeltra.lacecode.language.Span
import io.github.theaeltra.lacecode.language.editsOf
import io.github.theaeltra.lacecode.language.fixesOf
import io.github.theaeltra.lacecode.settings.SettingValues
import io.github.theaeltra.lacecode.settings.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Those who can change a whole file. Every question can throw [RpcFailure]. */
internal interface Tidiers {
    fun formatters(file: OpenFile): List<Formatter>

    /** Text edits. */
    suspend fun format(file: OpenFile, formatter: Formatter, options: JSONObject): JSONArray?

    /** The answers of all linters to `textDocument/codeAction`. */
    suspend fun fixAll(file: OpenFile, whole: Span): List<Any?>

    /** The text edits that extensions want before [file] is stored. */
    suspend fun beforeSave(file: OpenFile): JSONArray?
}

internal class ServerTidiers(private val servers: LanguageServers) : Tidiers {
    override fun formatters(file: OpenFile) = servers.formatters(file)

    override suspend fun format(file: OpenFile, formatter: Formatter, options: JSONObject): JSONArray? {
        val server = servers.serverFor(file)?.takeIf { it.known.id == formatter.id }
            ?: servers.guestServer
            ?: throw RpcFailure(RpcFailure.GONE, "no server")
        return servers.ask(server, file, "textDocument/formatting") {
            put("options", options)
            if (server.guest != null) put("formatter", formatter.id)
        } as? JSONArray
    }

    override suspend fun fixAll(file: OpenFile, whole: Span): List<Any?> =
        servers.askAll(file, "textDocument/codeAction") {
            val context = JSONObject()
                .put("diagnostics", JSONArray())
                .put("only", JSONArray().put("source.fixAll"))
                .put("triggerKind", 2)
            put("range", whole.json())
            put("context", context)
        }.map { it.second }

    override suspend fun beforeSave(file: OpenFile): JSONArray? {
        val guest = servers.guestServer?.takeIf { it.state == ServerState.Ready } ?: return null
        return servers.ask(guest, file, "textDocument/willSaveWaitUntil") { put("reason", 1) } as? JSONArray
    }
}

/** Formats files, and tidies them before they are stored. Only for the main thread. */
internal class Tidying(
    private val tidiers: Tidiers,
    private val settings: () -> SettingValues,
    private val onReplaced: (OpenFile) -> Unit,
) {
    fun formatters(file: OpenFile): List<Formatter> = tidiers.formatters(file).distinctBy { it.id }

    /** Null when there is none, or when the user has to choose. */
    fun formatterOf(file: OpenFile): Formatter? {
        val all = formatters(file)
        val wanted = settings()[Settings.DefaultFormatter]
        return all.firstOrNull { it.id.equals(wanted, ignoreCase = true) } ?: all.singleOrNull()
    }

    /** False when the text changed in the meantime and stayed as it is. Throws [RpcFailure]. */
    suspend fun format(file: OpenFile, formatter: Formatter): Boolean {
        val text = file.text ?: return false
        val version = text.version
        val bytes = text.snapshot()?.bytes ?: return false
        val usesTabs = withContext(Dispatchers.Default) { usesTabs(bytes.decodeToString()) }
            ?: !settings()[Settings.InsertSpaces]
        val options = JSONObject()
            .put("tabSize", (text as? EditorDocument)?.indentWidth ?: settings()[Settings.TabSize])
            .put("insertSpaces", !usesTabs)
            .put("trimTrailingWhitespace", true)
        if (text.version != version) return false
        return use(file, version, tidiers.format(file, formatter, options))
    }

    /** Whatever goes wrong here leaves the text as it is. */
    suspend fun beforeSave(file: OpenFile) {
        val values = settings()
        if (values[Settings.FixOnSave]) attempt { fixAll(file) }
        if (values[Settings.FormatOnSave]) formatterOf(file)?.let { attempt { format(file, it) } }
        attempt {
            val version = file.text?.version ?: return@attempt
            use(file, version, tidiers.beforeSave(file))
        }
    }

    private suspend fun attempt(work: suspend () -> Unit) {
        try {
            work()
        } catch (_: RpcFailure) {
            // Saving is more important.
        }
    }

    private suspend fun fixAll(file: OpenFile) {
        val text = file.text ?: return
        val version = text.version
        val bytes = text.snapshot()?.bytes ?: return
        val whole = withContext(Dispatchers.Default) { wholeOf(bytes.decodeToString()) }
        if (text.version != version) return
        for (answer in tidiers.fixAll(file, whole)) {
            // The edits of a second linter fit only the text without those of the first.
            val edits = fixesOf(answer).firstNotNullOfOrNull { fix ->
                fix.edit?.let { editsFor(file.path, it) }?.takeIf { it.length() > 0 }
            } ?: continue
            use(file, version, edits)
            return
        }
    }

    /** Null when the edit also changes other files. */
    private fun editsFor(path: HostPath, edit: JSONObject): JSONArray? =
        editsOf(edit)?.singleOrNull()?.takeIf { it.path == path }?.edits

    private fun use(file: OpenFile, version: Long, edits: JSONArray?): Boolean {
        val text = file.text ?: return false
        if (edits == null || edits.length() == 0) return text.version == version
        if (!text.applyEdits(version, edits)) return false
        onReplaced(file)
        return true
    }
}

/** Null when no line says it. */
internal fun usesTabs(text: String): Boolean? {
    val firsts = text.lineSequence().mapNotNull { it.firstOrNull() }
    val (tabs, blanks) = firsts.filter { it == '\t' || it == ' ' }.partition { it == '\t' }
    return if (tabs.isEmpty() && blanks.isEmpty()) null else tabs.size > blanks.size
}

private fun wholeOf(text: String): Span {
    val lines = text.count { it == '\n' }
    return Span(Point(0, 0), Point(lines, text.length - (text.lastIndexOf('\n') + 1)))
}
