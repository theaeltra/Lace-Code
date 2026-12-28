package io.github.theaeltra.lacecode.host

import java.io.ByteArrayOutputStream
import org.json.JSONArray
import org.json.JSONObject

/** What Git is in the middle of, for example because of a conflict. */
internal enum class GitOperation(val wire: String) {
    Merge("merge"),
    Rebase("rebase"),
    CherryPick("cherry_pick"),
    Revert("revert"),
}

internal data class GitEntry(
    val path: HostPath,
    /** Where a renamed file was before. */
    val original: HostPath?,
    /** The letters of `git status`. A dot means unchanged, a question mark untracked. */
    val index: Char,
    val worktree: Char,
    val isConflict: Boolean,
    val isSubmodule: Boolean,
)

internal data class GitState(
    val root: HostPath,
    val gitDir: HostPath? = null,
    /** Null when no branch is checked out. */
    val branch: String? = null,
    /** Null before the first commit. */
    val commit: String? = null,
    val upstream: String? = null,
    val ahead: Int = 0,
    val behind: Int = 0,
    val operation: GitOperation? = null,
    /** The message that Git prepared, for example for a merge. */
    val message: String? = null,
    val entries: List<GitEntry> = emptyList(),
    val isTruncated: Boolean = false,
)

internal data class GitBranch(
    val name: String,
    val isRemote: Boolean,
    val isCurrent: Boolean,
    val upstream: String?,
    val subject: String,
)

/** [id] is in the trash of the host. Null when there was nothing to keep. */
internal data class Discarded(val path: HostPath, val id: String?)

internal class GitBlob(val id: String, val bytes: ByteArray)

internal enum class GitAction(val wire: String) {
    Init("init"),
    Fetch("fetch"),
    Pull("pull"),
    PullMerge("pull_merge"),
    Push("push"),
    Publish("publish"),
    Abort("abort"),
    Continue("continue"),
}

internal enum class GitSwitch(val wire: String) { Switch("switch"), Create("create"), Track("track") }

/** Git in Termux. Only for folders that the user trusts. All functions throw [HostException]. */
internal interface HostGit {
    /** Null when [folder] is in no repository. */
    suspend fun status(folder: HostPath): GitState?

    /** The content in the last commit or in the index. Null when the file is not there. */
    suspend fun content(root: HostPath, path: HostPath, fromHead: Boolean): GitBlob?

    suspend fun stage(root: HostPath, paths: List<HostPath>)

    suspend fun unstage(root: HostPath, paths: List<HostPath>)

    /** Stages [content] for [path], if [expected] is still what is staged. */
    suspend fun stageContent(root: HostPath, path: HostPath, expected: String?, content: ByteArray)

    /** Goes back to what is staged. The files are kept in the trash. */
    suspend fun discard(root: HostPath, paths: List<HostPath>): List<Discarded>

    suspend fun commit(root: HostPath, message: String, amend: Boolean)

    suspend fun branches(root: HostPath): List<GitBranch>

    suspend fun switchTo(root: HostPath, branch: String, how: GitSwitch)

    /** [onProgress] is called on a worker. */
    suspend fun run(root: HostPath, action: GitAction, onProgress: (String) -> Unit)

    /** Makes the folder [path]. [onProgress] is called on a worker. */
    suspend fun clone(url: String, path: HostPath, onProgress: (String) -> Unit): HostPath
}

internal class RemoteGit(private val connection: () -> HostConnection?) : HostGit {
    override suspend fun status(folder: HostPath) = gitState(host().request("git.status", inside(folder)))

    override suspend fun content(root: HostPath, path: HostPath, fromHead: Boolean): GitBlob? {
        val params = inside(root).put("path", below(root, path)).put("from", if (fromHead) "head" else "index")
        val bytes = ByteArrayOutputStream()
        return try {
            val answer = host().read("git.content", params) { bytes.write(it) }
            GitBlob(answer.getString("id"), bytes.toByteArray())
        } catch (error: HostException) {
            if (error.code != "not_found") throw error
            null
        }
    }

    override suspend fun stage(root: HostPath, paths: List<HostPath>) {
        host().request("git.stage", inside(root, paths))
    }

    override suspend fun unstage(root: HostPath, paths: List<HostPath>) {
        host().request("git.unstage", inside(root, paths))
    }

    override suspend fun stageContent(root: HostPath, path: HostPath, expected: String?, content: ByteArray) {
        val params = inside(root).put("path", below(root, path)).putOpt("expected", expected)
        host().write("git.stage_content", params, content)
    }

    override suspend fun discard(root: HostPath, paths: List<HostPath>): List<Discarded> {
        val discarded = host().request("git.discard", inside(root, paths)).getJSONArray("discarded")
        return List(discarded.length()) { index ->
            val item = discarded.getJSONObject(index)
            Discarded(root.child(HostText.fromJson(item.get("path"))), item.text("id"))
        }
    }

    override suspend fun commit(root: HostPath, message: String, amend: Boolean) {
        host().request("git.commit", inside(root).put("message", message).put("amend", amend))
    }

    override suspend fun branches(root: HostPath): List<GitBranch> {
        val branches = host().request("git.branches", inside(root)).getJSONArray("branches")
        return List(branches.length()) { index ->
            val branch = branches.getJSONObject(index)
            GitBranch(
                name = branch.getString("name"),
                isRemote = branch.getBoolean("remote"),
                isCurrent = branch.getBoolean("current"),
                upstream = branch.text("upstream"),
                subject = branch.getString("subject"),
            )
        }
    }

    override suspend fun switchTo(root: HostPath, branch: String, how: GitSwitch) {
        host().request("git.switch", inside(root).put("branch", branch).put("action", how.wire))
    }

    override suspend fun run(root: HostPath, action: GitAction, onProgress: (String) -> Unit) {
        host().read("git.run", inside(root).put("action", action.wire), ProgressLines(onProgress)::take)
    }

    override suspend fun clone(url: String, path: HostPath, onProgress: (String) -> Unit): HostPath {
        val params = JSONObject().put("url", url).put("path", path.json())
        val answer = host().read("git.clone", params, ProgressLines(onProgress)::take)
        return HostPath(HostText.fromJson(answer.get("path")))
    }

    private fun host() = connection() ?: throw HostException("disconnected", "not connected")

    private fun inside(folder: HostPath) = JSONObject().put("folder", folder.json())

    private fun inside(root: HostPath, paths: List<HostPath>) =
        inside(root).put("paths", JSONArray().apply { paths.forEach { put(below(root, it)) } })

    private fun below(root: HostPath, path: HostPath) =
        HostText.json(path.text.removePrefix(root.text).removePrefix("/"))
}

/** Hands on the newest line of the progress that Git prints. Git ends such lines with a carriage return. */
internal class ProgressLines(private val onLine: (String) -> Unit) {
    private val rest = ByteArrayOutputStream()

    fun take(part: ByteArray) {
        var newest = ""
        var start = 0
        for (index in part.indices) {
            if (part[index] != CARRIAGE_RETURN && part[index] != NEWLINE) continue
            rest.write(part, start, index - start)
            start = index + 1
            val line = rest.toString("UTF-8").trim()
            if (line.isNotEmpty()) newest = line
            rest.reset()
        }
        rest.write(part, start, part.size - start)
        if (newest.isNotEmpty()) onLine(newest)
    }

    private companion object {
        const val CARRIAGE_RETURN = '\r'.code.toByte()
        const val NEWLINE = '\n'.code.toByte()
    }
}

/** Null when the folder is in no repository. */
internal fun gitState(json: JSONObject): GitState? {
    val root = json.path("root") ?: return null
    val entries = json.getJSONArray("entries")
    return GitState(
        root = root,
        gitDir = json.path("git_dir"),
        branch = json.text("branch"),
        commit = json.text("commit"),
        upstream = json.text("upstream"),
        ahead = json.getInt("ahead"),
        behind = json.getInt("behind"),
        operation = json.text("operation")?.let { name -> GitOperation.entries.firstOrNull { it.wire == name } },
        message = json.text("message"),
        entries = List(entries.length()) { index ->
            val entry = entries.getJSONObject(index)
            GitEntry(
                path = root.child(HostText.fromJson(entry.get("path"))),
                original = entry.opt("original")?.let { root.child(HostText.fromJson(it)) },
                index = entry.getString("index").first(),
                worktree = entry.getString("worktree").first(),
                isConflict = entry.optBoolean("conflict"),
                isSubmodule = entry.optBoolean("submodule"),
            )
        },
        isTruncated = json.optBoolean("truncated"),
    )
}

private fun JSONObject.text(key: String): String? = if (has(key)) getString(key) else null

private fun JSONObject.path(key: String): HostPath? = opt(key)?.let { HostPath(HostText.fromJson(it)) }
