package io.github.theaeltra.lacecode.host

import org.json.JSONException
import org.json.JSONObject

/** GitHub's own program, through which the built-in agent reaches Copilot. */
internal data class CopilotEngine(
    /** GitHub makes it only for some systems. */
    val isSupported: Boolean,
    val isInstalled: Boolean,
    /** In bytes. */
    val download: Long,
)

/** Every call can throw [HostException]. */
internal interface HostCopilot {
    suspend fun state(): CopilotEngine

    /** Downloads it from where GitHub publishes it. [onProgress] gets bytes and their total, on a worker thread. */
    suspend fun install(onProgress: (Long, Long) -> Unit): CopilotEngine

    suspend fun remove(): CopilotEngine
}

internal class RemoteCopilot(private val connection: () -> HostConnection?) : HostCopilot {
    private fun host() = connection() ?: throw HostException("disconnected", "not connected")

    override suspend fun state(): CopilotEngine = copilotEngine(host().request("copilot.state"))

    override suspend fun install(onProgress: (Long, Long) -> Unit): CopilotEngine {
        val lines = ProgressLines { line -> copilotProgress(line)?.let { (done, total) -> onProgress(done, total) } }
        return copilotEngine(host().read("copilot.install", JSONObject(), lines::take))
    }

    override suspend fun remove(): CopilotEngine = copilotEngine(host().request("copilot.remove"))
}

internal fun copilotEngine(json: JSONObject) = CopilotEngine(
    isSupported = json.getBoolean("supported"),
    isInstalled = json.getBoolean("installed"),
    download = json.getLong("download"),
)

internal fun copilotProgress(line: String): Pair<Long, Long>? = try {
    val json = JSONObject(line)
    json.getLong("done") to json.getLong("total")
} catch (_: JSONException) {
    null
}
