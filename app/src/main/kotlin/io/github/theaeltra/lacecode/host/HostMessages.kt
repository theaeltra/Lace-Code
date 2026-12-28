package io.github.theaeltra.lacecode.host

import org.json.JSONArray
import org.json.JSONObject

/** Events from `lace_client::Session`. */
sealed interface HostEvent {
    data class Connected(val installedMs: Long?, val connectedMs: Long) : HostEvent

    data class Failed(val reason: String, val message: String) : HostEvent

    data class Result(val id: Long, val value: JSONObject) : HostEvent

    data class Error(val id: Long, val code: String, val message: String) : HostEvent

    data object Closed : HostEvent
}

class HostException(val code: String, message: String) : Exception(message)

data class HostInfo(val version: String, val pid: Long, val home: String, val outdated: OutdatedHost?)

/** An older host that still runs terminals or agents. */
data class OutdatedHost(val version: String, val terminals: Int, val agents: Int)

data class FolderListing(val path: String, val entries: List<FolderEntry>, val truncated: Boolean)

data class FolderEntry(val name: String, val isFolder: Boolean)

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
            "closed" -> HostEvent.Closed
            else -> throw IllegalArgumentException("unknown event: $type")
        }
    }

    fun info(value: JSONObject) = HostInfo(
        version = value.getString("version"),
        pid = value.getLong("pid"),
        home = pathText(value.get("home")),
        outdated = value.optJSONObject("outdated")?.let {
            OutdatedHost(it.getString("version"), it.getInt("terminals"), it.getInt("agents"))
        },
    )

    fun listing(value: JSONObject) = FolderListing(
        path = pathText(value.get("path")),
        entries = value.getJSONArray("entries").objects().map {
            FolderEntry(pathText(it.get("name")), it.getString("kind") == "folder")
        },
        truncated = value.optBoolean("truncated"),
    )

    /** Names that are not valid UTF-8 arrive as `{"raw": "<hex>"}`. */
    private fun pathText(value: Any): String = when (value) {
        is JSONObject -> value.getString("raw").chunked(2)
            .map { it.toInt(16).toByte() }
            .toByteArray()
            .decodeToString()
        else -> value.toString()
    }

    private fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }
}
