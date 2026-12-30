package io.github.theaeltra.lacecode.workbench

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.host.HostClient
import io.github.theaeltra.lacecode.host.ServerClient
import io.github.theaeltra.lacecode.host.SshHosts
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private const val MAX_RECENT = 20

/** The servers that were used, newest first, and the one that is open. Without one the phone is open. */
internal data class ServerList(val recent: List<String> = emptyList(), val open: String? = null) {
    fun opened(server: String) = ServerList((listOf(server) + (recent - server)).take(MAX_RECENT), server)

    fun closed() = copy(open = null)

    fun without(server: String) = copy(recent = recent - server)
}

internal class ServerStorage(private val folder: File) {
    private val file = File(folder, "servers.json")

    fun load(): ServerList {
        val json = readJson(file) ?: return ServerList()
        val names = json.optJSONArray("recent") ?: JSONArray()
        return ServerList(
            recent = (0 until names.length()).map { names.optString(it) }.filter { it.isNotEmpty() },
            open = json.optString("open").ifEmpty { null },
        )
    }

    fun save(list: ServerList) {
        val json = JSONObject().put("recent", JSONArray(list.recent))
        if (list.open != null) json.put("open", list.open)
        replace(file, json.toString().toByteArray())
    }

    /** Projects and unsaved text of a server. The same path on the phone is another file. */
    fun folderOf(server: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(server.toByteArray())
        return File(File(folder, "servers"), hash.take(8).joinToString("") { "%02x".format(it) })
    }
}

/**
 * Switches between the phone and servers. Only one workbench exists at a time, so the settings
 * have one writer, and text of one machine never reaches another. Only for the main thread.
 */
internal class Servers(private val context: Context, private val phone: HostClient) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val storage = ServerStorage(context.filesDir)
    private var isSwitching = false

    var list by mutableStateOf(storage.load())
        private set
    var workbench by mutableStateOf(create(list.open))
        private set

    suspend fun hosts(): SshHosts = phone.ssh.hosts()

    /** Removes the name only. Unsaved text of the server stays. */
    fun forget(server: String) = save(list.without(server))

    /** Opens a server, or the phone when there is none. Stays when unsaved text could not be kept. */
    fun switchTo(server: String?) {
        val old = workbench
        if (isSwitching || old.server == server) return
        isSwitching = true
        scope.launch {
            try {
                if (!old.close()) return@launch
                save(if (server == null) list.closed() else list.opened(server))
                val new = create(server)
                new.transfers.system = old.transfers.system
                old.transfers.system = null
                new.host.visible = old.host.visible
                new.agentWork.onVisible(old.agentWork.isVisible)
                new.onVisible(old.agentWork.isVisible)
                workbench = new
                (old.host as? ServerClient)?.close()
            } finally {
                isSwitching = false
            }
        }
    }

    private fun create(server: String?): Workbench {
        val host = if (server == null) phone else ServerClient(context, phone, server)
        val folder = if (server == null) context.filesDir else storage.folderOf(server)
        return Workbench(context, host, server, folder, this)
    }

    private fun save(new: ServerList) {
        list = new
        try {
            storage.save(new)
        } catch (_: IOException) {
            // Only the list of names is lost.
        }
    }
}
