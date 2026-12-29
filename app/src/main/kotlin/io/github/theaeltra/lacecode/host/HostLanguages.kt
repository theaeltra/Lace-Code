package io.github.theaeltra.lacecode.host

import kotlinx.coroutines.channels.ReceiveChannel
import org.json.JSONArray
import org.json.JSONObject

/** How a language server ended. */
internal data class ServerEnd(
    /** The host ended it because the app was away for a while. */
    val isRested: Boolean = false,
    /** What is wrong with what it sent. */
    val problem: String? = null,
    /** The last words it wrote for people. */
    val words: String = "",
)

/** Language servers inside Termux. Every call can throw [HostException]. */
internal interface HostLanguages {
    /** Those of [programs] that are installed. */
    suspend fun find(programs: List<String>): Set<String>

    /**
     * Runs a server until it ends, or until the call is cancelled. [input] is one JSON
     * message per part, with a line end. [onMessage] gets one message at a time, on a worker thread.
     */
    suspend fun run(
        folder: HostPath,
        command: List<String>,
        input: ReceiveChannel<ByteArray>,
        onMessage: (String) -> Unit,
    ): ServerEnd

    /** Ends all servers after [seconds] unless it is called again. Null keeps them. */
    suspend fun rest(seconds: Int?)
}

internal class RemoteLanguages(private val connection: () -> HostConnection?) : HostLanguages {
    private fun host() = connection() ?: throw HostException("disconnected", "not connected")

    override suspend fun find(programs: List<String>): Set<String> {
        val found = host().request("lsp.find", JSONObject().put("programs", JSONArray(programs))).getJSONArray("found")
        return List(found.length(), found::getString).toSet()
    }

    override suspend fun run(
        folder: HostPath,
        command: List<String>,
        input: ReceiveChannel<ByteArray>,
        onMessage: (String) -> Unit,
    ): ServerEnd {
        val params = JSONObject().put("folder", folder.json()).put("command", JSONArray(command))
        val end = host().exchange("lsp.run", params, input, Lines(onMessage)::take)
        return ServerEnd(
            isRested = end.optBoolean("rested"),
            problem = end.opt("problem") as? String,
            words = end.optString("words"),
        )
    }

    override suspend fun rest(seconds: Int?) {
        host().request("lsp.rest", JSONObject().putOpt("seconds", seconds))
    }
}
