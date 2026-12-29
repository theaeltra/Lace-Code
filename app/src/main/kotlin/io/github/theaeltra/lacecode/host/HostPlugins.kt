package io.github.theaeltra.lacecode.host

import java.io.InputStream
import org.json.JSONArray
import org.json.JSONObject

/** An extension with a program, unpacked inside Termux. */
internal data class PluginEntry(
    /** `publisher.name` in small letters. */
    val id: String,
    val version: String,
    val folder: HostPath,
    /** A folder of the user, which is only referred to. */
    val isLinked: Boolean,
    /** The text of its `package.json`. */
    val manifest: String,
    /** The text of its `package.nls.json`. */
    val names: String?,
)

/** What is installed, and what is needed to run it. */
internal data class PluginList(
    val plugins: List<PluginEntry>,
    /** The file that `node` runs. It loads the extensions. */
    val program: HostPath,
    /** Where extensions keep their own data. */
    val storage: HostPath,
)

/** Extensions with a program inside Termux. Installing runs nothing. Every call can throw [HostException]. */
internal interface HostPlugins {
    suspend fun list(): PluginList

    /** Installs a `.vsix`, and replaces other versions of it. [open] runs on a worker thread. */
    suspend fun install(open: () -> InputStream): PluginEntry

    /** Uses the extension in the folder [path] from where it is. */
    suspend fun link(path: HostPath): PluginEntry

    /** Installs from a Git address. [onProgress] gets Git's words, on a worker thread. */
    suspend fun clone(url: String, onProgress: (String) -> Unit): PluginEntry

    suspend fun remove(id: String)
}

internal class RemotePlugins(private val connection: () -> HostConnection?) : HostPlugins {
    private fun host() = connection() ?: throw HostException("disconnected", "not connected")

    override suspend fun list(): PluginList = pluginList(host().request("plugin.list"))

    override suspend fun install(open: () -> InputStream): PluginEntry =
        pluginEntry(host().write("plugin.install", JSONObject(), open))

    override suspend fun link(path: HostPath): PluginEntry =
        pluginEntry(host().request("plugin.link", JSONObject().put("path", path.json())))

    override suspend fun clone(url: String, onProgress: (String) -> Unit): PluginEntry =
        pluginEntry(host().read("plugin.clone", JSONObject().put("url", url), ProgressLines(onProgress)::take))

    override suspend fun remove(id: String) {
        host().request("plugin.remove", JSONObject().put("id", id))
    }
}

internal fun pluginList(json: JSONObject): PluginList {
    val plugins = json.optJSONArray("plugins") ?: JSONArray()
    return PluginList(
        plugins = List(plugins.length()) { pluginEntry(plugins.getJSONObject(it)) },
        program = HostPath(HostText.fromJson(json.get("program"))),
        storage = HostPath(HostText.fromJson(json.get("storage"))),
    )
}

internal fun pluginEntry(json: JSONObject) = PluginEntry(
    id = json.getString("id"),
    version = json.getString("version"),
    folder = HostPath(HostText.fromJson(json.get("folder"))),
    isLinked = json.optBoolean("linked"),
    manifest = json.getJSONObject("manifest").toString(),
    names = json.optJSONObject("names")?.toString(),
)
