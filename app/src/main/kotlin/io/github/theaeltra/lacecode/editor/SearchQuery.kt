package io.github.theaeltra.lacecode.editor

import org.json.JSONArray
import org.json.JSONObject

/** What to look for in a text. */
internal data class SearchQuery(
    val text: String,
    val matchCase: Boolean = false,
    val isWord: Boolean = false,
    val isRegex: Boolean = false,
) {
    val options get() = (if (matchCase) 1 else 0) or (if (isWord) 2 else 0) or (if (isRegex) 4 else 0)
}

/** A match with the line it is in. */
internal data class TextMatch(
    /** Its place among all matches of the file. */
    val number: Int,
    /** From 1, like [column], which counts characters. */
    val line: Int,
    val column: Int,
    /** The line, shortened around the match. */
    val text: String,
    val start: Int,
    val end: Int,
    val replacement: String? = null,
)

/** The matches of an open text in this [version]. */
internal class TextMatches(val version: Long, val matches: List<TextMatch>)

/** Reads what the host and the editor write in the same form. */
internal fun textMatches(matches: JSONArray): List<TextMatch> = List(matches.length()) { number ->
    val match: JSONObject = matches.getJSONObject(number)
    TextMatch(
        number = number,
        line = match.getInt("line"),
        column = match.getInt("column"),
        text = match.getString("text"),
        start = match.getInt("start"),
        end = match.getInt("end"),
        replacement = if (match.has("replacement")) match.getString("replacement") else null,
    )
}
