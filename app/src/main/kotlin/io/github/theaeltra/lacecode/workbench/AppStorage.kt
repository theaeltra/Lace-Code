package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.editor.ScrollPlace
import io.github.theaeltra.lacecode.host.FileVersion
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostText
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal data class AppState(
    val recents: List<HostPath> = emptyList(),
    /** Opened again when the app starts. */
    val last: HostPath? = null,
    val home: HostPath? = null,
    /** Where the folder browser was. */
    val browsed: HostPath? = null,
    val wrap: Boolean = true,
    val showsKeyRow: Boolean = true,
    /** The keys above the keyboard as the user wrote them. Null for the usual ones. */
    val keyRow: String? = null,
    /** What the agent button runs. Null for the usual one. */
    val agent: String? = null,
    /** The command of the agent in the panel, or null for the usual one. */
    val panelAgent: String? = null,
    val themes: ThemeChoice = ThemeChoice(),
    /** Null = Lace's own icons. */
    val iconTheme: String? = null,
    /** Android's question about notifications was shown. It is only asked once. */
    val askedToNotify: Boolean = false,
    /** Projects on shared storage whose limits the user has seen. */
    val accepted: Set<HostPath> = emptySet(),
    /** Folders that may make Git and other tools run programs, with everything in them. */
    val trusted: Set<HostPath> = emptySet(),
    /** Projects for which the user does not want to be asked about trust again. */
    val restricted: Set<HostPath> = emptySet(),
) {
    fun trusts(folder: HostPath) = trusted.any { folder.isIn(it) }

    fun opened(root: HostPath) =
        copy(recents = (listOf(root) + (recents - root)).take(MAX_RECENTS), last = root)

    private companion object {
        const val MAX_RECENTS = 20
    }
}

internal data class SavedFile(
    val id: String,
    val path: HostPath,
    val preview: Boolean = false,
    val anchor: Int = 0,
    val head: Int = 0,
    val place: ScrollPlace? = null,
)

internal data class Session(
    val files: List<SavedFile> = emptyList(),
    val active: String? = null,
    val expanded: Set<HostPath> = emptySet(),
    val recent: List<HostPath> = emptyList(),
)

/** Unsaved text, with the version of the file it started from. */
internal class Backup(val path: HostPath, val version: FileVersion?, val content: ByteArray)

/**
 * What the app keeps in its own storage. Every call blocks. The caller runs
 * them one after another, so that a later write cannot be overtaken.
 */
internal class AppStorage(private val folder: File) {
    private val stateFile = File(folder, "state.json")

    fun load(): AppState {
        val json = readJson(stateFile) ?: return AppState()
        return AppState(
            recents = json.paths("recents"),
            last = json.path("last"),
            home = json.path("home"),
            browsed = json.path("browsed"),
            wrap = json.optBoolean("wrap", true),
            showsKeyRow = json.optBoolean("showsKeyRow", true),
            keyRow = if (json.has("keyRow")) json.getString("keyRow") else null,
            agent = if (json.has("agent")) json.getString("agent") else null,
            panelAgent = if (json.has("panelAgent")) json.getString("panelAgent") else null,
            themes = themes(json),
            iconTheme = if (json.has("iconTheme")) json.getString("iconTheme") else null,
            askedToNotify = json.optBoolean("askedToNotify"),
            accepted = json.paths("accepted").toSet(),
            trusted = json.paths("trusted").toSet(),
            restricted = json.paths("restricted").toSet(),
        )
    }

    fun save(state: AppState) {
        val json = JSONObject()
            .put("recents", state.recents.json())
            .putOpt("last", state.last?.json())
            .putOpt("home", state.home?.json())
            .putOpt("browsed", state.browsed?.json())
            .put("wrap", state.wrap)
            .put("showsKeyRow", state.showsKeyRow)
            .putOpt("keyRow", state.keyRow)
            .putOpt("agent", state.agent)
            .putOpt("panelAgent", state.panelAgent)
            .put("theme", state.themes.theme)
            .putOpt("iconTheme", state.iconTheme)
            .put("followsSystem", state.themes.followsSystem)
            .put("lightTheme", state.themes.light)
            .put("darkTheme", state.themes.dark)
            .put("askedToNotify", state.askedToNotify)
            .put("accepted", state.accepted.json())
            .put("trusted", state.trusted.json())
            .put("restricted", state.restricted.json())
        replace(stateFile, json.toString().toByteArray())
    }

    private fun themes(json: JSONObject): ThemeChoice {
        val usual = ThemeChoice()
        return ThemeChoice(
            theme = json.optString("theme", usual.theme),
            followsSystem = json.optBoolean("followsSystem"),
            light = json.optString("lightTheme", usual.light),
            dark = json.optString("darkTheme", usual.dark),
        )
    }

    fun project(root: HostPath): ProjectStorage {
        val digest = MessageDigest.getInstance("SHA-256").digest(HostText.encode(root.text))
        val name = digest.take(8).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return ProjectStorage(File(folder, "projects/$name"))
    }
}

internal class ProjectStorage(private val folder: File) {
    private val sessionFile = File(folder, "session.json")
    private val tasksFile = File(folder, "tasks.json")

    fun session(): Session {
        val json = readJson(sessionFile) ?: return Session()
        val files = json.optJSONArray("files") ?: JSONArray()
        return Session(
            files = (0 until files.length()).mapNotNull { index -> files.optJSONObject(index)?.let(::savedFile) },
            active = json.optString("active").ifEmpty { null },
            expanded = json.paths("expanded").toSet(),
            recent = json.paths("recent"),
        )
    }

    fun save(session: Session) {
        val files = JSONArray()
        for (file in session.files) {
            val json = JSONObject()
                .put("id", file.id)
                .put("path", file.path.json())
                .put("preview", file.preview)
                .put("anchor", file.anchor)
                .put("head", file.head)
            file.place?.let { json.put("place", JSONArray().put(it.position).put(it.hidden).put(it.x)) }
            files.put(json)
        }
        val json = JSONObject()
            .put("files", files)
            .putOpt("active", session.active)
            .put("expanded", session.expanded.json())
            .put("recent", session.recent.json())
        replace(sessionFile, json.toString().toByteArray())
    }

    /** The commands that the user saved for the Run button. */
    fun commands(): SavedCommands {
        val json = readJson(tasksFile) ?: return SavedCommands()
        val commands = json.optJSONArray("commands") ?: JSONArray()
        val last = json.optJSONObject("last")
        return SavedCommands(
            commands = (0 until commands.length()).map { index ->
                val command = commands.getJSONObject(index)
                SavedCommand(command.getString("name"), command.getString("command"))
            },
            last = last?.let { LastTask(it.getString("name"), it.getBoolean("isSaved")) },
        )
    }

    fun saveCommands(saved: SavedCommands) {
        val commands = saved.commands.map { JSONObject().put("name", it.name).put("command", it.command) }
        val last = saved.last?.let { JSONObject().put("name", it.name).put("isSaved", it.isSaved) }
        val json = JSONObject().put("commands", JSONArray(commands)).putOpt("last", last)
        replace(tasksFile, json.toString().toByteArray())
    }

    /** Ids of the texts that were not saved. */
    fun backups(): Set<String> =
        folder.list().orEmpty().filter { it.startsWith(BACKUP) && !it.endsWith(TEMPORARY) }
            .map { it.removePrefix(BACKUP) }.toSet()

    /** Null when there is none. */
    fun backup(id: String): Backup? {
        val bytes = try {
            File(folder, BACKUP + id).readBytes()
        } catch (_: IOException) {
            return null
        }
        val end = bytes.indexOf('\n'.code.toByte())
        if (end < 0) return null
        return try {
            val json = JSONObject(String(bytes, 0, end))
            val version = if (json.has("hash")) FileVersion(json.getLong("size"), json.getString("hash")) else null
            Backup(json.path("path") ?: return null, version, bytes.copyOfRange(end + 1, bytes.size))
        } catch (_: JSONException) {
            null
        }
    }

    /** The description and the text are one file, so they always belong together. */
    fun saveBackup(id: String, backup: Backup) {
        val json = JSONObject().put("path", backup.path.json())
        backup.version?.let { json.put("size", it.size).put("hash", it.hash) }
        replace(File(folder, BACKUP + id), (json.toString() + "\n").toByteArray(), backup.content)
    }

    fun deleteBackup(id: String) {
        File(folder, BACKUP + id).delete()
    }

    private fun savedFile(json: JSONObject): SavedFile? {
        val place = json.optJSONArray("place")
        return SavedFile(
            id = json.optString("id").ifEmpty { return null },
            path = json.path("path") ?: return null,
            preview = json.optBoolean("preview"),
            anchor = json.optInt("anchor"),
            head = json.optInt("head"),
            place = place?.let { ScrollPlace(it.optInt(0), it.optInt(1), it.optInt(2)) },
        )
    }

    private companion object {
        const val BACKUP = "backup-"
    }
}

private const val TEMPORARY = ".new"

/** The old content stays until the new one is complete. */
internal fun replace(file: File, vararg parts: ByteArray) {
    val folder = file.parentFile!!
    if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) throw IOException("cannot create $folder")
    val temporary = File(folder, file.name + TEMPORARY)
    try {
        FileOutputStream(temporary).use { stream ->
            parts.forEach(stream::write)
            stream.fd.sync()
        }
        if (!temporary.renameTo(file)) throw IOException("cannot replace ${file.name}")
    } finally {
        temporary.delete()
    }
}

/** Null when missing or damaged. */
private fun readJson(file: File): JSONObject? = try {
    JSONObject(file.readText())
} catch (_: IOException) {
    null
} catch (_: JSONException) {
    null
}

private fun Collection<HostPath>.json() = JSONArray().also { array -> forEach { array.put(it.json()) } }

private fun JSONObject.path(key: String): HostPath? = opt(key)?.let { HostPath(HostText.fromJson(it)) }

private fun JSONObject.paths(key: String): List<HostPath> {
    val array = optJSONArray(key) ?: return emptyList()
    return (0 until array.length()).map { HostPath(HostText.fromJson(array.get(it))) }
}
