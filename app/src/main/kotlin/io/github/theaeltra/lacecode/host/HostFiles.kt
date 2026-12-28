package io.github.theaeltra.lacecode.host

import java.io.ByteArrayOutputStream
import org.json.JSONArray
import org.json.JSONObject

data class FolderListing(val path: HostPath, val entries: List<FolderEntry>, val truncated: Boolean)

/** [name] can hold escaped bytes, see [HostText]. */
data class FolderEntry(val name: String, val isFolder: Boolean, val symlink: Boolean = false)

/** Which content a file has. */
data class FileVersion(val size: Long, val hash: String)

class FileContent(val bytes: ByteArray, val version: FileVersion, val writable: Boolean)

data class Moved(val path: HostPath, val replaced: String?)

/** What a save expects to find on disk. */
sealed interface Expected {
    data class Version(val version: FileVersion) : Expected

    data object Absent : Expected
}

enum class OnConflict(val wire: String) { Fail("fail"), Replace("replace"), KeepBoth("keep_both") }

/** Files in Termux. Everything throws [HostException]. See `docs/PROTOCOL.md`. */
interface HostFiles {
    suspend fun list(path: HostPath): FolderListing

    /** The version of a file, which means reading all of it on the other side. */
    suspend fun version(path: HostPath): FileVersion

    suspend fun read(path: HostPath, limit: Long): FileContent

    /** [direct] writes into the file itself. It is only for folders that refuse new files. */
    suspend fun write(path: HostPath, content: ByteArray, expected: Expected, direct: Boolean = false): FileVersion

    suspend fun create(path: HostPath)

    suspend fun createFolder(path: HostPath)

    suspend fun rename(from: HostPath, to: HostPath, onConflict: OnConflict = OnConflict.Fail): Moved

    suspend fun copy(from: HostPath, to: HostPath, onConflict: OnConflict = OnConflict.Fail): Moved

    /** Returns an id for [restore]. */
    suspend fun trash(path: HostPath): String

    suspend fun restore(id: String): HostPath

    /** Replaces the folders to watch. */
    suspend fun watch(folders: List<HostPath>)
}

internal class RemoteFiles(private val connection: () -> HostConnection?) : HostFiles {
    private fun host() = connection() ?: throw HostException("disconnected", "not connected")

    private fun path(path: HostPath) = JSONObject().put("path", path.json())

    override suspend fun list(path: HostPath) =
        HostMessages.listing(host().request("fs.list", path(path)))

    override suspend fun version(path: HostPath): FileVersion {
        val answer = host().request("fs.stat", path(path).put("version", true))
        val version = answer.optJSONObject("version") ?: throw HostException("not_a_file", "not a file")
        return HostMessages.version(version)
    }

    override suspend fun read(path: HostPath, limit: Long): FileContent {
        val bytes = ByteArrayOutputStream()
        val answer = host().read("fs.read", path(path).put("limit", limit), bytes::write)
        return FileContent(
            bytes.toByteArray(),
            HostMessages.version(answer.getJSONObject("version")),
            answer.optBoolean("writable", true),
        )
    }

    override suspend fun write(path: HostPath, content: ByteArray, expected: Expected, direct: Boolean): FileVersion {
        val wanted: Any = when (expected) {
            Expected.Absent -> "absent"
            is Expected.Version -> JSONObject().put(
                "version",
                JSONObject().put("size", expected.version.size).put("hash", expected.version.hash),
            )
        }
        val params = path(path).put("expected", wanted).put("direct", direct)
        return HostMessages.version(host().write("fs.write", params, content).getJSONObject("version"))
    }

    override suspend fun create(path: HostPath) {
        host().request("fs.create", path(path))
    }

    override suspend fun createFolder(path: HostPath) {
        host().request("fs.mkdir", path(path))
    }

    override suspend fun rename(from: HostPath, to: HostPath, onConflict: OnConflict) =
        move("fs.rename", from, to, onConflict)

    override suspend fun copy(from: HostPath, to: HostPath, onConflict: OnConflict) =
        move("fs.copy", from, to, onConflict)

    private suspend fun move(method: String, from: HostPath, to: HostPath, onConflict: OnConflict): Moved {
        val params = JSONObject()
            .put("from", from.json())
            .put("to", to.json())
            .put("on_conflict", onConflict.wire)
        val answer = host().request(method, params)
        return Moved(
            HostPath(HostText.fromJson(answer.get("path"))),
            if (answer.isNull("replaced")) null else answer.getString("replaced"),
        )
    }

    override suspend fun trash(path: HostPath): String = host().request("fs.trash", path(path)).getString("id")

    override suspend fun restore(id: String) =
        HostPath(HostText.fromJson(host().request("fs.restore", JSONObject().put("id", id)).get("path")))

    override suspend fun watch(folders: List<HostPath>) {
        val paths = JSONArray()
        folders.forEach { paths.put(it.json()) }
        host().request("watch.set", JSONObject().put("paths", paths))
    }
}
