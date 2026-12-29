package io.github.theaeltra.lacecode.extension

import io.github.theaeltra.lacecode.text.plainJson
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Comments and pairs of a language. Null means that the extension does not say. Its regular expressions are
 * written for JavaScript and are not used.
 */
internal data class LanguageRules(
    val line: String? = null,
    val block: Pair<String, String>? = null,
    val pairs: List<String>? = null,
) {
    /** For the editor core, which keeps its own rules for what is missing. */
    fun json() = JSONObject().apply {
        line?.let { put("line", it) }
        block?.let { (open, close) -> put("block", JSONArray(listOf(open, close))) }
        pairs?.let { put("pairs", JSONArray(it)) }
    }.toString()
}

internal fun readLanguageRules(text: String): LanguageRules = try {
    val json = JSONObject(plainJson(text))
    val comments = json.optJSONObject("comments")
    LanguageRules(
        line = comments?.string("lineComment") ?: comments?.optJSONObject("lineComment")?.string("comment"),
        block = comments?.optJSONArray("blockComment")?.let(::pairOf),
        pairs = json.optJSONArray("autoClosingPairs")?.let(::pairsOf),
    )
} catch (_: JSONException) {
    throw ExtensionProblem(Flaw.Broken)
} catch (_: StackOverflowError) {
    throw ExtensionProblem(Flaw.Broken)
}

/** Only pairs of single characters can be closed. */
private fun pairsOf(list: JSONArray) = List(list.length()) { list.opt(it) }
    .mapNotNull { entry ->
        when (entry) {
            is JSONArray -> pairOf(entry)
            is JSONObject -> entry.string("open")?.let { open -> entry.string("close")?.let { open to it } }
            else -> null
        }
    }
    .filter { (open, close) -> open.length == 1 && close.length == 1 }
    .map { (open, close) -> open + close }
    .distinct()

private fun pairOf(list: JSONArray): Pair<String, String>? {
    val open = (list.opt(0) as? String)?.takeIf { it.isNotBlank() } ?: return null
    val close = (list.opt(1) as? String)?.takeIf { it.isNotBlank() } ?: return null
    return open to close
}
