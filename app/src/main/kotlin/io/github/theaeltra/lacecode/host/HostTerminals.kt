package io.github.theaeltra.lacecode.host

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.channels.ReceiveChannel
import org.json.JSONArray
import org.json.JSONObject

/** Why the output of a terminal ended. */
internal sealed interface TerminalEnd {
    /** Both are null when nobody could see how it ended. */
    data class Exited(val code: Int?, val signal: Int?) : TerminalEnd

    /** Another attachment took over. */
    data object Replaced : TerminalEnd

    /** The app took no output for a while. The program runs on. */
    data object Behind : TerminalEnd
}

internal data class TerminalEntry(
    val id: String,
    val folder: HostPath,
    /** The program in the foreground. */
    val process: String?,
    val directory: HostPath?,
    /** Something other than the shell is in the foreground. */
    val isBusy: Boolean,
    val exit: TerminalEnd.Exited?,
    /** What an agent runs in it. Null in the terminals of the user. */
    val command: String? = null,
)

/** The terminals inside Termux. They run on without the app. Every call can throw [HostException]. */
internal interface HostTerminals {
    /** Starts the user's shell in [folder] and returns the id. */
    suspend fun open(folder: HostPath, rows: Int, columns: Int): String

    /**
     * Sends [input] to the terminal and its output from [offset] on to [sink], until one of them ends. [onStart]
     * comes first: where the output really starts, and up to where any app has seen it. Both run on a worker thread.
     */
    suspend fun attach(
        id: String,
        offset: Long,
        input: ReceiveChannel<ByteArray>,
        onStart: (start: Long, seen: Long) -> Unit,
        sink: (ByteArray) -> Unit,
    ): TerminalEnd

    suspend fun resize(id: String, rows: Int, columns: Int)

    /** Ends the shell and what it runs. */
    suspend fun close(id: String)

    suspend fun list(): List<TerminalEntry>
}

internal class RemoteTerminals(private val connection: () -> HostConnection?) : HostTerminals {
    private fun host() = connection() ?: throw HostException("disconnected", "not connected")

    private fun size(rows: Int, columns: Int) = JSONObject().put("rows", rows).put("columns", columns)

    override suspend fun open(folder: HostPath, rows: Int, columns: Int): String =
        host().request("pty.open", size(rows, columns).put("folder", folder.json())).getString("id")

    override suspend fun attach(
        id: String,
        offset: Long,
        input: ReceiveChannel<ByteArray>,
        onStart: (start: Long, seen: Long) -> Unit,
        sink: (ByteArray) -> Unit,
    ): TerminalEnd {
        val params = JSONObject().put("id", id).put("offset", offset)
        return terminalEnd(host().exchange("pty.attach", params, input, OutputStart(onStart, sink)::take))
    }

    override suspend fun resize(id: String, rows: Int, columns: Int) {
        host().request("pty.resize", size(rows, columns).put("id", id))
    }

    override suspend fun close(id: String) {
        host().request("pty.close", JSONObject().put("id", id))
    }

    override suspend fun list(): List<TerminalEntry> = terminalEntries(host().request("pty.list"))
}

/** Splits the two numbers at the start of the output from the output itself. */
internal class OutputStart(
    private val onStart: (start: Long, seen: Long) -> Unit,
    private val sink: (ByteArray) -> Unit,
) {
    private val header = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)

    fun take(part: ByteArray) {
        if (!header.hasRemaining()) return sink(part)
        val size = minOf(header.remaining(), part.size)
        header.put(part, 0, size)
        if (header.hasRemaining()) return
        onStart(header.getLong(0), header.getLong(8))
        if (size < part.size) sink(part.copyOfRange(size, part.size))
    }
}

internal fun terminalEnd(answer: JSONObject): TerminalEnd = when (answer.getString("end")) {
    "replaced" -> TerminalEnd.Replaced
    "behind" -> TerminalEnd.Behind
    else -> exited(answer)
}

private fun exited(json: JSONObject) = TerminalEnd.Exited(json.number("code"), json.number("signal"))

private fun JSONObject.number(name: String): Int? = if (isNull(name)) null else getInt(name)

internal fun terminalEntries(answer: JSONObject): List<TerminalEntry> {
    val entries = answer.optJSONArray("terminals") ?: JSONArray()
    return List(entries.length()) { index ->
        val entry = entries.getJSONObject(index)
        TerminalEntry(
            id = entry.getString("id"),
            folder = HostPath(HostText.fromJson(entry.get("folder"))),
            process = if (entry.isNull("process")) null else entry.getString("process"),
            directory = if (entry.isNull("directory")) null else HostPath(HostText.fromJson(entry.get("directory"))),
            isBusy = entry.optBoolean("busy"),
            exit = entry.optJSONObject("exit")?.let(::exited),
            command = if (entry.isNull("command")) null else entry.getString("command"),
        )
    }
}
