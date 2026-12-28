package io.github.theaeltra.lacecode.host

import org.json.JSONArray
import org.json.JSONObject

/** Events from `lace_client::Session`. */
sealed interface HostEvent {
    data class Connected(val installedMs: Long?, val connectedMs: Long) : HostEvent

    data class Failed(val reason: String, val message: String) : HostEvent

    data class Result(val id: Long, val value: JSONObject) : HostEvent

    data class Error(val id: Long, val code: String, val message: String) : HostEvent

    /** Something the host reports by itself, such as `watch.changed`. */
    data class Host(val name: String, val data: JSONObject) : HostEvent

    data object Closed : HostEvent
}

class HostException(val code: String, message: String) : Exception(message)

data class HostInfo(val version: String, val pid: Long, val home: HostPath, val outdated: OutdatedHost?)

/** An older host that still runs terminals or agents. */
data class OutdatedHost(val version: String, val terminals: Int, val agents: Int)

/** Entries of the watched folders that changed. With [rescan], anything may have. */
data class Changes(val paths: List<HostPath>, val rescan: Boolean)

/** Turns JSON from the native library into the types above. */
object HostMessages {
    fun event(json: String): HostEvent {
        val event = JSONObject(json)
        return when (val type = event.getString("type")) {
            "connected" -> HostEvent.Connected(
                installedMs = if (event.has("installed_ms")) event.getLong("installed_ms") else null,
                connectedMs = event.getLong("connected_ms"),
            )
            "failed" -> HostEvent.Failed(event.getString("reason"), event.getString("message"))
            "result" -> HostEvent.Result(
                event.getLong("id"),
                event.optJSONObject("value") ?: JSONObject(),
            )
            "error" -> {
                val error = event.getJSONObject("error")
                HostEvent.Error(event.getLong("id"), error.getString("code"), error.getString("message"))
            }
            "host" -> HostEvent.Host(event.getString("event"), event.optJSONObject("data") ?: JSONObject())
            "closed" -> HostEvent.Closed
            else -> throw IllegalArgumentException("unknown event: $type")
        }
    }

    fun info(value: JSONObject) = HostInfo(
        version = value.getString("version"),
        pid = value.getLong("pid"),
        home = HostPath(HostText.fromJson(value.get("home"))),
        outdated = value.optJSONObject("outdated")?.let {
            OutdatedHost(it.getString("version"), it.getInt("terminals"), it.getInt("agents"))
        },
    )

    fun listing(value: JSONObject) = FolderListing(
        path = HostPath(HostText.fromJson(value.get("path"))),
        entries = value.getJSONArray("entries").objects().map {
            FolderEntry(
                name = HostText.fromJson(it.get("name")),
                isFolder = it.getString("kind") == "folder",
                symlink = it.optBoolean("symlink"),
            )
        },
        truncated = value.optBoolean("truncated"),
    )

    fun version(value: JSONObject) = FileVersion(value.getLong("size"), value.getString("hash"))

    fun changes(value: JSONObject): Changes {
        val paths = value.optJSONArray("paths") ?: JSONArray()
        return Changes(
            List(paths.length()) { HostPath(HostText.fromJson(paths.get(it))) },
            value.optBoolean("rescan"),
        )
    }

    private fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }
}
