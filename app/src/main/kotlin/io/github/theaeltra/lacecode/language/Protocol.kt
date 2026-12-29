package io.github.theaeltra.lacecode.language

import io.github.theaeltra.lacecode.agent.fileUri
import io.github.theaeltra.lacecode.agent.items
import io.github.theaeltra.lacecode.agent.objects
import io.github.theaeltra.lacecode.agent.text
import io.github.theaeltra.lacecode.extension.Snippet
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostText
import java.io.ByteArrayOutputStream
import org.json.JSONArray
import org.json.JSONObject

/** A place as language servers count: from 0, the character in UTF-16. */
internal data class Point(val line: Int, val character: Int) : Comparable<Point> {
    override fun compareTo(other: Point) = compareValuesBy(this, other, Point::line, Point::character)

    fun json(): JSONObject = JSONObject().put("line", line).put("character", character)
}

internal data class Span(val start: Point, val end: Point) {
    operator fun contains(point: Point) = point in start..end

    fun json(): JSONObject = JSONObject().put("start", start.json()).put("end", end.json())
}

private fun JSONObject.point(name: String) =
    optJSONObject(name).let { Point(it?.optInt("line") ?: 0, it?.optInt("character") ?: 0) }

internal fun JSONObject.span(name: String): Span? =
    optJSONObject(name)?.let { Span(it.point("start"), it.point("end")) }

/** The path of a `file` address, or null for another one. */
internal fun pathOf(uri: String): HostPath? {
    if (!uri.startsWith("file://", ignoreCase = true)) return null
    val path = uri.substring("file://".length).let { it.substring(it.indexOf('/').coerceAtLeast(0)) }
    if (!path.startsWith('/')) return null
    val bytes = ByteArrayOutputStream(path.length)
    var index = 0
    while (index < path.length) {
        val byte = if (path[index] == '%') path.substring(index + 1).take(2).toIntOrNull(16) else null
        if (byte != null && index + 2 < path.length) {
            bytes.write(byte)
            index += 3
        } else {
            val end = if (path[index].isHighSurrogate() && index + 1 < path.length) index + 2 else index + 1
            bytes.write(path.substring(index, end).toByteArray())
            index = end
        }
    }
    return HostPath(HostText.decode(bytes.toByteArray()))
}

internal fun documentOf(path: HostPath): JSONObject = JSONObject().put("uri", fileUri(path))

internal enum class Severity { Error, Warning, Information, Hint }

internal data class Diagnostic(
    val span: Span,
    val severity: Severity,
    val message: String,
    val source: String?,
    val code: String?,
    /** Only says that something is not used, so it is dimmed instead of marked. */
    val isUnused: Boolean,
    /** As the server sent it. It wants it back when asked for fixes. */
    val raw: JSONObject,
)

internal fun diagnosticsOf(items: JSONArray?): List<Diagnostic> = items.items<JSONObject>().mapNotNull { item ->
    Diagnostic(
        span = item.span("range") ?: return@mapNotNull null,
        severity = Severity.entries.getOrElse(item.optInt("severity", 1) - 1) { Severity.Error },
        message = item.optString("message").trim(),
        source = item.text("source"),
        code = item.opt("code")?.takeIf { it is String || it is Number }?.toString(),
        isUnused = item.optInt("severity", 1) >= 3 && item.optJSONArray("tags").items<Number>().any { it.toInt() == 1 },
        raw = item,
    )
}

/** The form that the editor takes: five numbers for each. */
internal fun numbersOf(diagnostics: List<Diagnostic>) = IntArray(diagnostics.size * 5).also { numbers ->
    diagnostics.forEachIndexed { index, it ->
        numbers[index * 5] = it.span.start.line
        numbers[index * 5 + 1] = it.span.start.character
        numbers[index * 5 + 2] = it.span.end.line
        numbers[index * 5 + 3] = it.span.end.character
        numbers[index * 5 + 4] = if (it.isUnused) 4 else it.severity.ordinal
    }
}

/** One entry of the suggestion list. */
internal data class Suggestion(
    val label: String,
    /** Follows the label directly, such as the parameters. */
    val suffix: String? = null,
    val detail: String? = null,
    /** The number in the protocol, 0 for none. */
    val kind: Int = 0,
    val filter: String = label,
    val order: String = label,
    val insert: String = label,
    val isSnippet: Boolean = false,
    /** What it replaces, as it was when the server was asked. Null for the word before the cursor. */
    val span: Span? = null,
    val edits: JSONArray? = null,
    val isPreselected: Boolean = false,
    /** As the server sent it. Null for one of Lace or an extension. */
    val raw: JSONObject? = null,
)

internal class SuggestionList(val items: List<Suggestion>, val isIncomplete: Boolean)

internal const val SNIPPET_KIND = 15

internal fun suggestionsOf(result: Any?): SuggestionList {
    val list = result as? JSONObject
    val defaults = list?.optJSONObject("itemDefaults")
    val items = (result as? JSONArray ?: list?.optJSONArray("items")).items<JSONObject>()
    return SuggestionList(items.mapNotNull { suggestionOf(it, defaults) }, list?.optBoolean("isIncomplete") == true)
}

internal fun suggestionOf(item: JSONObject, defaults: JSONObject? = null): Suggestion? {
    val label = item.text("label") ?: return null
    if (defaults != null && !item.has("data")) item.putOpt("data", defaults.opt("data"))
    val edit = item.optJSONObject("textEdit")
    val extra = item.optJSONObject("labelDetails")
    val range = defaults?.optJSONObject("editRange")
    val common = if (range?.has("start") == true) defaults.span("editRange") else range?.span("insert")
    val plain = item.text("insertText") ?: label
    return Suggestion(
        label = label.trim(),
        suffix = extra?.text("detail"),
        detail = extra?.text("description") ?: item.text("detail"),
        kind = item.optInt("kind"),
        filter = item.text("filterText") ?: label.trim(),
        order = item.text("sortText") ?: label,
        insert = edit?.text("newText") ?: common?.let { item.text("textEditText") } ?: plain,
        isSnippet = item.optInt("insertTextFormat", defaults?.optInt("insertTextFormat") ?: 1) == 2,
        span = edit?.let { it.span("range") ?: it.span("insert") } ?: common,
        edits = item.optJSONArray("additionalTextEdits"),
        isPreselected = item.optBoolean("preselect"),
        raw = item,
    )
}

internal fun suggestionsOf(snippets: List<Snippet>) = snippets.flatMap { snippet ->
    snippet.prefixes.map { prefix ->
        Suggestion(
            label = prefix,
            detail = snippet.description ?: snippet.name,
            kind = SNIPPET_KIND,
            insert = snippet.body,
            isSnippet = true,
        )
    }
}

internal data class Place(val path: HostPath, val span: Span)

/** The places in the answer to a definition or references request. Other addresses than files are left out. */
internal fun placesOf(result: Any?): List<Place> {
    val items = if (result is JSONObject) listOf(result) else (result as? JSONArray).items<JSONObject>()
    return items.mapNotNull { item ->
        val uri = item.text("uri") ?: item.text("targetUri") ?: return@mapNotNull null
        val span = item.span("range") ?: item.span("targetSelectionRange") ?: item.span("targetRange")
        Place(pathOf(uri) ?: return@mapNotNull null, span ?: return@mapNotNull null)
    }.distinct()
}

/** Markdown for the info about something in the text. Empty when there is none. */
internal fun infoOf(result: Any?): String = markdownOf((result as? JSONObject)?.opt("contents"))

/** Text of the protocol: a string, marked text, a code block, or a list of these. */
internal fun markdownOf(content: Any?): String = when (content) {
    is String -> content.trim()
    is JSONArray -> content.items<Any>().map(::markdownOf).filter { it.isNotEmpty() }.joinToString("\n\n---\n\n")
    is JSONObject -> {
        val value = content.text("value").orEmpty().trim()
        val language = content.text("language")
        when {
            value.isEmpty() -> ""
            language != null || content.text("kind") == "plaintext" -> "```${language.orEmpty()}\n$value\n```"
            else -> value
        }
    }
    else -> ""
}

/** The call around the cursor. [active] marks the parameter being typed in [label]. */
internal data class Signature(val label: String, val active: IntRange?)

internal fun signatureOf(result: Any?): Signature? {
    val help = result as? JSONObject ?: return null
    val signatures = help.objects("signatures")
    val signature = signatures.getOrNull(help.optInt("activeSignature")) ?: signatures.firstOrNull() ?: return null
    val label = signature.text("label") ?: return null
    val index = signature.optInt("activeParameter", help.optInt("activeParameter"))
    val parameter = signature.objects("parameters").getOrNull(index)?.opt("label")
    val active = when (parameter) {
        is JSONArray -> parameter.optInt(0) until parameter.optInt(1)
        is String -> label.indexOf(parameter, startIndex = label.indexOf('(').coerceAtLeast(0))
            .takeIf { it >= 0 }?.let { it until it + parameter.length }
        else -> null
    }
    return Signature(label, active?.takeIf { !it.isEmpty() && it.first >= 0 && it.last < label.length })
}

/** Something the server offers to do at a place. */
internal data class Fix(
    val title: String,
    val edit: JSONObject?,
    val command: JSONObject?,
    val isPreferred: Boolean,
    val raw: JSONObject,
) {
    val isComplete get() = edit != null || command != null
}

internal fun fixesOf(result: Any?): List<Fix> = (result as? JSONArray).items<JSONObject>().mapNotNull(::fixOf)
    .sortedByDescending { it.isPreferred }

internal fun fixOf(item: JSONObject): Fix? {
    val title = item.text("title") ?: return null
    if (item.has("disabled")) return null
    // A plain command has its name where an action has a whole command.
    val command = if (item.opt("command") is String) item else item.optJSONObject("command")
    return Fix(title, item.optJSONObject("edit"), command, item.optBoolean("isPreferred"), item)
}

/** Changes to one file. [version] is the text they were made for, null when the server does not say. */
internal class FileEdits(val path: HostPath, val version: Long?, val edits: JSONArray)

/** Null when it also creates, renames, or deletes files, or names something that is no file. */
internal fun editsOf(edit: JSONObject): List<FileEdits>? {
    val listed = edit.optJSONArray("documentChanges")
    if (listed != null) {
        val changes = listed.items<JSONObject>().map { change ->
            val document = change.optJSONObject("textDocument") ?: return null
            val version = (document.opt("version") as? Number)?.toLong()
            FileEdits(pathOf(document.optString("uri")) ?: return null, version, change.getJSONArray("edits"))
        }
        // Two lists for one file would be made for two states of it.
        return changes.takeIf { list -> list.distinctBy { it.path }.size == list.size }
    }
    val changes = edit.optJSONObject("changes") ?: return emptyList()
    return changes.keys().asSequence().toList().map { uri ->
        FileEdits(pathOf(uri) ?: return null, null, changes.getJSONArray(uri))
    }
}

/** What a server said it can do. */
internal class Abilities(private val json: JSONObject) {
    val sendsWholeText: Boolean
        get() = kindOfSync() == 1

    val wantsChanges get() = kindOfSync() != 0

    val completes get() = has("completionProvider")
    val completionTriggers get() = json.optJSONObject("completionProvider").characters("triggerCharacters")
    val signatureTriggers get() = json.optJSONObject("signatureHelpProvider").characters("triggerCharacters")
    val resolvesCompletion get() = json.optJSONObject("completionProvider")?.optBoolean("resolveProvider") == true
    val resolvesFixes get() = json.optJSONObject("codeActionProvider")?.optBoolean("resolveProvider") == true
    val preparesRename get() = json.optJSONObject("renameProvider")?.optBoolean("prepareProvider") == true

    /** Null when it does not want to know about saving, else whether it wants the text again. */
    val savesWithText: Boolean?
        get() = when (val save = json.optJSONObject("textDocumentSync")?.opt("save")) {
            true -> false
            is JSONObject -> save.optBoolean("includeText")
            else -> null
        }

    /** Whether it answers the requests of [provider], such as `hoverProvider`. */
    fun has(provider: String): Boolean {
        val value = json.opt(provider)
        return value != null && value != false && value != JSONObject.NULL
    }

    private fun kindOfSync() = when (val sync = json.opt("textDocumentSync")) {
        is Number -> sync.toInt()
        is JSONObject -> sync.optInt("change")
        else -> 0
    }

    private fun JSONObject?.characters(name: String) = this?.optJSONArray(name).items<String>().toSet()
}

/** What Lace can do, for `initialize`. */
internal fun clientCapabilities(): JSONObject = JSONObject(
    """
    {
      "general": {"positionEncodings": ["utf-16"]},
      "workspace": {
        "applyEdit": true, "configuration": true, "workspaceFolders": true,
        "workspaceEdit": {"documentChanges": true}, "executeCommand": {}
      },
      "window": {"workDoneProgress": false},
      "textDocument": {
        "synchronization": {"didSave": true},
        "publishDiagnostics": {"versionSupport": true, "tagSupport": {"valueSet": [1, 2]}},
        "completion": {
          "contextSupport": true,
          "completionItem": {
            "snippetSupport": true, "labelDetailsSupport": true, "preselectSupport": true,
            "documentationFormat": ["markdown", "plaintext"],
            "resolveSupport": {"properties": ["documentation", "detail", "additionalTextEdits"]}
          },
          "completionList": {"itemDefaults": ["editRange", "insertTextFormat", "data"]}
        },
        "hover": {"contentFormat": ["markdown", "plaintext"]},
        "signatureHelp": {
          "signatureInformation": {
            "parameterInformation": {"labelOffsetSupport": true}, "activeParameterSupport": true
          }
        },
        "definition": {"linkSupport": true},
        "references": {}, "formatting": {},
        "rename": {"prepareSupport": true},
        "codeAction": {
          "codeActionLiteralSupport": {"codeActionKind": {"valueSet": ["", "quickfix", "refactor", "source"]}},
          "isPreferredSupport": true, "disabledSupport": true, "dataSupport": true,
          "resolveSupport": {"properties": ["edit"]}
        }
      }
    }
    """,
)
