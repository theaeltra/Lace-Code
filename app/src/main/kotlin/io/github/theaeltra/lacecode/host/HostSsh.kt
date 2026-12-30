package io.github.theaeltra.lacecode.host

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.channels.ReceiveChannel
import org.json.JSONObject

/** The servers that the user's own SSH configuration names. */
internal data class SshHosts(val names: List<String>, val isInstalled: Boolean)

internal sealed interface SshReport {
    data class Question(val id: Int, val text: String, val isConfirmation: Boolean) : SshReport

    data object Started : SshReport
}

/** How `ssh` ended. [code] is the one of the script, or 255 for a problem of `ssh` itself. */
data class SshEnd(val code: Int?, val isStarted: Boolean, val words: String)

/** The `ssh` program in Termux. All functions throw [HostException]. */
internal interface HostSsh {
    suspend fun hosts(): SshHosts

    /**
     * Runs [script] on [server], from where [port] of the app can be reached. Lasts until the connection to the server
     * ends. [answers] has parts from [sshAnswer]. [onReport] runs on a worker thread.
     */
    suspend fun run(
        server: String,
        port: Int,
        script: String,
        answers: ReceiveChannel<ByteArray>,
        onReport: (SshReport) -> Unit,
    ): SshEnd
}

internal class RemoteSsh(private val connection: () -> HostConnection?) : HostSsh {
    override suspend fun hosts(): SshHosts = sshHosts(host().request("ssh.hosts"))

    override suspend fun run(
        server: String,
        port: Int,
        script: String,
        answers: ReceiveChannel<ByteArray>,
        onReport: (SshReport) -> Unit,
    ): SshEnd {
        val params = JSONObject().put("host", server).put("port", port).put("script", script)
        val lines = JsonLines { line -> sshReport(line)?.let(onReport) }
        return sshEnd(host().exchange("ssh.run", params, answers, lines::take))
    }

    private fun host() = connection() ?: throw HostException("disconnected", "not connected")
}

/** Puts lines together that arrive in parts. */
internal class JsonLines(private val onLine: (JSONObject) -> Unit) {
    private val rest = ByteArrayOutputStream()

    fun take(part: ByteArray) {
        for (byte in part) {
            if (byte != NEWLINE) {
                rest.write(byte.toInt())
                continue
            }
            val line = rest.toString("UTF-8")
            rest.reset()
            if (line.isNotBlank()) onLine(JSONObject(line))
        }
    }

    private companion object {
        const val NEWLINE = '\n'.code.toByte()
    }
}

internal fun sshHosts(json: JSONObject): SshHosts {
    val names = json.getJSONArray("hosts")
    return SshHosts(List(names.length()) { names.getString(it) }, json.getBoolean("installed"))
}

/** Null for a kind that this version does not know. */
internal fun sshReport(json: JSONObject): SshReport? = when (json.getString("type")) {
    "question" -> SshReport.Question(json.getInt("id"), json.getString("text"), json.getBoolean("confirm"))
    "started" -> SshReport.Started
    else -> null
}

internal fun sshEnd(json: JSONObject) = SshEnd(
    code = if (json.isNull("code")) null else json.getInt("code"),
    isStarted = json.getBoolean("started"),
    words = json.getString("words"),
)

/** A null [text] means that the user does not want to answer. */
internal fun sshAnswer(id: Int, text: String?): ByteArray =
    (JSONObject().put("id", id).putOpt("text", text).toString() + "\n").toByteArray()
