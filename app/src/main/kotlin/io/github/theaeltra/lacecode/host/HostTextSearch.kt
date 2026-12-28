package io.github.theaeltra.lacecode.host

import io.github.theaeltra.lacecode.editor.SearchQuery
import io.github.theaeltra.lacecode.editor.TextMatch
import io.github.theaeltra.lacecode.editor.textMatches
import java.io.ByteArrayOutputStream
import org.json.JSONArray
import org.json.JSONObject

internal data class TextSearch(
    val query: SearchQuery,
    /** Patterns as in `.gitignore`, separated by commas. */
    val include: String = "",
    val exclude: String = "",
    /** Asks for a preview of each replacement. */
    val replacement: String? = null,
)

internal data class FileMatches(
    val path: HostPath,
    /** Null when the matches are in the unsaved text of an open file. */
    val version: FileVersion?,
    val matches: List<TextMatch>,
    /** The version of the unsaved text. */
    val textVersion: Long = 0,
)

internal class SearchEnd(
    val isTruncated: Boolean,
    /** The files that were left to the app, without those the search does not cover. */
    val skipped: List<HostPath>,
)

internal class Replaced(
    /** For undoing. Null when nothing was changed. */
    val id: String?,
    val files: Int,
    val matches: Int,
    /** Files that were left as they were, with the error code. */
    val failed: Map<HostPath, String>,
)

/** Finds and replaces text in the files of a folder. Every call can throw [HostException]. */
internal interface HostTextSearch {
    /** Calls [onFound] on a worker thread for each file, in no order. */
    suspend fun search(
        folder: HostPath,
        search: TextSearch,
        skip: List<HostPath>,
        onFound: (FileMatches) -> Unit,
    ): SearchEnd

    /** Replaces the listed matches in files that have not changed since. */
    suspend fun replace(folder: HostPath, query: SearchQuery, replacement: String, files: List<FileMatches>): Replaced

    suspend fun undo(folder: HostPath, id: String): Replaced
}

internal class RemoteTextSearch(private val connection: () -> HostConnection?) : HostTextSearch {
    private fun host() = connection() ?: throw HostException("disconnected", "not connected")

    override suspend fun search(
        folder: HostPath,
        search: TextSearch,
        skip: List<HostPath>,
        onFound: (FileMatches) -> Unit,
    ): SearchEnd {
        val params = JSONObject()
            .put("folder", folder.json())
            .put("query", json(search.query))
            .put("include", search.include)
            .put("exclude", search.exclude)
            .putOpt("replacement", search.replacement)
            .put("skip", JSONArray(skip.map { relative(folder, it) }))
        val lines = Lines { onFound(fileMatches(folder, JSONObject(it))) }
        val end = host().read("find.text", params, lines::take)
        val skipped = end.optJSONArray("skipped") ?: JSONArray()
        return SearchEnd(
            isTruncated = end.optBoolean("truncated"),
            skipped = List(skipped.length()) { folder.child(HostText.fromJson(skipped.get(it))) },
        )
    }

    override suspend fun replace(
        folder: HostPath,
        query: SearchQuery,
        replacement: String,
        files: List<FileMatches>,
    ): Replaced {
        val list = files.map { file ->
            val version = checkNotNull(file.version)
            JSONObject()
                .put("path", relative(folder, file.path))
                .put("version", JSONObject().put("size", version.size).put("hash", version.hash))
                .put("matches", JSONArray(file.matches.map { it.number }))
        }
        val params = JSONObject()
            .put("folder", folder.json())
            .put("query", json(query))
            .put("replacement", replacement)
            .put("files", JSONArray(list))
        return replaced(folder, host().request("find.replace", params))
    }

    override suspend fun undo(folder: HostPath, id: String): Replaced =
        replaced(folder, host().request("find.undo", JSONObject().put("id", id)))

    private fun json(query: SearchQuery) = JSONObject()
        .put("text", query.text)
        .put("match_case", query.matchCase)
        .put("whole_word", query.isWord)
        .put("regex", query.isRegex)

    private fun relative(folder: HostPath, path: HostPath) =
        HostText.json(path.text.removePrefix(folder.text).removePrefix("/"))
}

/** Puts lines together that arrive in any pieces. */
internal class Lines(private val onLine: (String) -> Unit) {
    private val rest = ByteArrayOutputStream()

    fun take(part: ByteArray) {
        var start = 0
        for (index in part.indices) {
            if (part[index] != '\n'.code.toByte()) continue
            rest.write(part, start, index - start)
            onLine(rest.toString("UTF-8"))
            rest.reset()
            start = index + 1
        }
        rest.write(part, start, part.size - start)
    }
}

internal fun fileMatches(folder: HostPath, file: JSONObject) = FileMatches(
    path = folder.child(HostText.fromJson(file.get("path"))),
    version = HostMessages.version(file.getJSONObject("version")),
    matches = textMatches(file.getJSONArray("matches")),
)

internal fun replaced(folder: HostPath, answer: JSONObject): Replaced {
    val failed = answer.optJSONArray("failed") ?: JSONArray()
    return Replaced(
        id = if (answer.has("id")) answer.getString("id") else null,
        files = answer.getInt("files"),
        matches = answer.optInt("matches"),
        failed = (0 until failed.length()).associate {
            val file = failed.getJSONObject(it)
            folder.child(HostText.fromJson(file.get("path"))) to file.getJSONObject("error").getString("code")
        },
    )
}
