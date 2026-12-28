package io.github.theaeltra.lacecode.host

import org.json.JSONObject

/** A file below the searched folder. */
internal data class FoundFile(
    val path: HostPath,
    /** Where the letters of the query are in the path from the searched folder on. */
    val matches: List<Int> = emptyList(),
)

/** Looks through whole folders inside Termux. Every call can throw [HostException]. */
internal interface HostSearch {
    /**
     * The best [limit] files for [query], or any files when it is empty. The names are kept by the host until
     * [refresh].
     */
    suspend fun files(folder: HostPath, query: String, limit: Int, refresh: Boolean): List<FoundFile>
}

internal class RemoteSearch(private val connection: () -> HostConnection?) : HostSearch {
    private fun host() = connection() ?: throw HostException("disconnected", "not connected")

    override suspend fun files(folder: HostPath, query: String, limit: Int, refresh: Boolean): List<FoundFile> {
        val params = JSONObject()
            .put("folder", folder.json())
            .put("query", query)
            .put("limit", limit)
            .put("refresh", refresh)
        return foundFiles(folder, host().request("find.files", params))
    }
}

internal fun foundFiles(folder: HostPath, answer: JSONObject): List<FoundFile> {
    val files = answer.getJSONArray("files")
    return List(files.length()) { index ->
        val file = files.getJSONObject(index)
        val matches = file.optJSONArray("matches")
        FoundFile(
            path = folder.child(HostText.fromJson(file.get("path"))),
            matches = List(matches?.length() ?: 0) { matches!!.getInt(it) },
        )
    }
}
