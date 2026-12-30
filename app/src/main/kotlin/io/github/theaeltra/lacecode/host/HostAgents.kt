package io.github.theaeltra.lacecode.host

import java.io.ByteArrayOutputStream
import org.json.JSONArray
import org.json.JSONObject

/** One conversation with an agent, as the host stores it. */
internal data class AgentEntry(
    val id: String,
    val folder: HostPath,
    val command: List<String>,
    val title: String?,
    val state: String,
    /** A turn is running. */
    val isRunning: Boolean,
    /** How many requests wait for an answer of the user. */
    val waiting: Int,
    /** Milliseconds since 1970. */
    val updated: Long,
)

/** Why the host stopped sending the events of a session. */
internal enum class AgentEnd {
    /** The session was deleted. */
    Closed,

    /** The app did not take the events for a while. It can attach again. */
    Behind,
}

/**
 * Agents that run in Termux and speak the Agent Client Protocol. Only for folders that the user
 * trusts. Every call can throw [HostException].
 */
internal interface HostAgents {
    /** Starts a session and returns its id at once. How the start goes on comes as events. */
    suspend fun open(folder: HostPath, command: List<String>): String

    /** Starts the agent again for a session that has stopped. */
    suspend fun resume(id: String)

    /** Signs in and starts the agent. Only the built-in agent gets a [secret], and the host does not store it. */
    suspend fun authenticate(id: String, method: String, secret: JSONObject? = null)

    /** Gives all events after number [after] to [onEvent] on a worker, then new ones as they come. */
    suspend fun attach(id: String, after: Long, onEvent: (JSONObject) -> Unit): AgentEnd

    /** Starts a turn. [prompt] has content blocks of the protocol. */
    suspend fun prompt(id: String, prompt: JSONArray)

    suspend fun cancel(id: String)

    /** Makes the agent forget the message with the event number [turn] and everything after it. */
    suspend fun rewind(id: String, turn: Long)

    /** Answers the request that came with the event number [request]. */
    suspend fun answer(id: String, request: Long, result: JSONObject)

    /** [value] is a text or a Boolean. */
    suspend fun setOption(id: String, option: String, value: Any)

    /** Ends the session but keeps what was said. */
    suspend fun stop(id: String)

    suspend fun delete(id: String)

    /**
     * The content of a file from before the turn that began with event [turn]. Null when it did not
     * exist or was not kept. [path] is relative to the folder of the session.
     */
    suspend fun original(id: String, turn: Long, path: String): ByteArray?

    /** Puts files of [folder] back that are still as the turn left them. What they have now goes to the trash. */
    suspend fun revert(id: String, folder: HostPath, turn: Long, paths: List<String>): Reverted

    /** The sessions of [folder], newest first. */
    suspend fun list(folder: HostPath): List<AgentEntry>
}

/** The id of [Discarded] is null when there was no file to put into the trash. */
internal class Reverted(val files: List<Discarded>, val failed: List<HostException>)

internal class RemoteAgents(private val connection: () -> HostConnection?) : HostAgents {
    override suspend fun open(folder: HostPath, command: List<String>): String =
        host().request(
            "agent.open",
            JSONObject().put("folder", folder.json()).put("command", JSONArray(command)),
        ).getString("id")

    override suspend fun resume(id: String) = send("agent.resume", id)

    override suspend fun authenticate(id: String, method: String, secret: JSONObject?) =
        send("agent.authenticate", id) { put("method", method).putOpt("secret", secret) }

    override suspend fun attach(id: String, after: Long, onEvent: (JSONObject) -> Unit): AgentEnd {
        val lines = Lines { onEvent(JSONObject(it)) }
        val answer = host().read(
            "agent.attach",
            JSONObject().put("id", id).put("after", after),
            lines::take,
        )
        return if (answer.getString("end") == "behind") AgentEnd.Behind else AgentEnd.Closed
    }

    override suspend fun prompt(id: String, prompt: JSONArray) =
        send("agent.prompt", id) { put("prompt", prompt) }

    override suspend fun cancel(id: String) = send("agent.cancel", id)

    override suspend fun rewind(id: String, turn: Long) = send("agent.rewind", id) { put("turn", turn) }

    override suspend fun answer(id: String, request: Long, result: JSONObject) =
        send("agent.answer", id) { put("request", request).put("result", result) }

    override suspend fun setOption(id: String, option: String, value: Any) =
        send("agent.set_option", id) { put("option", option).put("value", value) }

    override suspend fun stop(id: String) = send("agent.stop", id)

    override suspend fun delete(id: String) = send("agent.delete", id)

    override suspend fun original(id: String, turn: Long, path: String): ByteArray? {
        val content = ByteArrayOutputStream()
        try {
            host().read(
                "agent.original",
                JSONObject().put("id", id).put("turn", turn).put("path", HostText.json(path)),
                content::write,
            )
        } catch (error: HostException) {
            if (error.code == "not_found") return null
            throw error
        }
        return content.toByteArray()
    }

    override suspend fun revert(id: String, folder: HostPath, turn: Long, paths: List<String>): Reverted {
        val names = JSONArray(paths.map(HostText::json))
        return reverted(
            folder,
            host().request("agent.revert", JSONObject().put("id", id).put("turn", turn).put("paths", names)),
        )
    }

    override suspend fun list(folder: HostPath): List<AgentEntry> =
        agentEntries(host().request("agent.list", JSONObject().put("folder", folder.json())))

    private suspend fun send(method: String, id: String, more: JSONObject.() -> Unit = {}) {
        host().request(method, JSONObject().put("id", id).apply(more))
    }

    private fun host() = connection() ?: throw HostException("disconnected", "not connected")
}

internal fun agentEntries(answer: JSONObject): List<AgentEntry> {
    val entries = answer.optJSONArray("sessions") ?: JSONArray()
    return List(entries.length()) { index ->
        val entry = entries.getJSONObject(index)
        val command = entry.optJSONArray("command") ?: JSONArray()
        AgentEntry(
            id = entry.getString("id"),
            folder = HostPath(HostText.fromJson(entry.get("folder"))),
            command = List(command.length(), command::getString),
            title = if (entry.isNull("title")) null else entry.getString("title"),
            state = entry.optString("state"),
            isRunning = entry.optBoolean("running"),
            waiting = entry.optInt("waiting"),
            updated = entry.optLong("updated"),
        )
    }
}

internal fun reverted(folder: HostPath, answer: JSONObject): Reverted {
    val files = answer.optJSONArray("reverted") ?: JSONArray()
    val failed = answer.optJSONArray("failed") ?: JSONArray()
    return Reverted(
        files = List(files.length()) { index ->
            val file = files.getJSONObject(index)
            Discarded(
                path = folder.child(HostText.fromJson(file.get("path"))),
                id = if (file.isNull("id")) null else file.getString("id"),
            )
        },
        failed = List(failed.length()) { index ->
            val error = failed.getJSONObject(index).getJSONObject("error")
            HostException(error.getString("code"), error.optString("message"))
        },
    )
}
