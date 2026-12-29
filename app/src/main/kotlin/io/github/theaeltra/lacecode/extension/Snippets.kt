package io.github.theaeltra.lacecode.extension

import io.github.theaeltra.lacecode.text.plainJson
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** A text that is inserted by its prefix or from a list. [languages] is empty when it fits all of its file. */
internal data class Snippet(
    val name: String,
    val prefixes: List<String>,
    val body: String,
    val description: String?,
    val languages: Set<String> = emptySet(),
)

/** Reads a snippet file. Entries that cannot be used are left out. */
internal fun readSnippets(text: String): List<Snippet> = try {
    val json = JSONObject(plainJson(text))
    json.keys().asSequence().toList().mapNotNull { name ->
        val entry = json.optJSONObject(name) ?: return@mapNotNull null
        val body = entry.lines("body").joinToString("\n")
        if (body.isEmpty()) return@mapNotNull null
        Snippet(
            name = name,
            prefixes = entry.lines("prefix").filter { it.isNotBlank() },
            body = body,
            description = entry.lines("description").joinToString(" ").takeIf { it.isNotBlank() },
            languages = entry.string("scope")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
                .orEmpty(),
        )
    }
} catch (_: JSONException) {
    throw ExtensionProblem(Flaw.Broken)
} catch (_: StackOverflowError) {
    throw ExtensionProblem(Flaw.Broken)
}

/** The snippet whose prefix ends [line], with that prefix. The longest one wins. */
internal fun snippetAtEnd(line: String, snippets: List<Snippet>): Pair<Snippet, String>? = snippets
    .flatMap { snippet -> snippet.prefixes.map { snippet to it } }
    .filter { (_, prefix) -> line.endsWith(prefix) && startsWord(line, line.length - prefix.length) }
    .maxByOrNull { (_, prefix) -> prefix.length }
    ?.let { (snippet, prefix) -> snippet.after(line.dropLast(prefix.length)) to prefix }

/** The tag of a snippet can follow a `<` that was typed already. */
internal fun Snippet.after(before: String) =
    if (body.startsWith('<') && before.endsWith('<')) copy(body = body.drop(1)) else this

/** The `for` at the end of `xfor` is not a prefix. */
private fun startsWord(line: String, start: Int) =
    start == 0 || !isWord(line[start]) || !isWord(line[start - 1])

internal fun isWord(char: Char) = char.isLetterOrDigit() || char == '_'

/** A value that is one text or a list of them. */
private fun JSONObject.lines(name: String): List<String> = when (val value = opt(name)) {
    is String -> listOf(value)
    is JSONArray -> List(value.length()) { value.opt(it) as? String }.filterNotNull()
    else -> emptyList()
}
