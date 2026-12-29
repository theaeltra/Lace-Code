package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.extension.ExtensionProblem
import io.github.theaeltra.lacecode.extension.Manifest
import io.github.theaeltra.lacecode.extension.readManifest
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostPlugins
import io.github.theaeltra.lacecode.host.PluginEntry
import io.github.theaeltra.lacecode.host.PluginList
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** An extension whose program is installed in Termux. */
internal class Program(val entry: PluginEntry, val manifest: Manifest) {
    val id get() = entry.id
}

/** What is needed to run the programs that the user turned on. */
internal data class ProgramSet(val program: HostPath, val storage: HostPath, val folders: List<HostPath>)

/**
 * The extensions with a program. Such a program can do in Termux whatever the user can, so each one runs only after he
 * turned it on. Only for the main thread.
 */
internal class Programs(
    private val scope: CoroutineScope,
    private val host: HostPlugins,
    private val notices: Notices,
    /** Keeps the ids of those that are turned on. */
    private val save: (Set<String>) -> Unit,
    /** Something else has to run now. */
    private val onChanged: () -> Unit,
) {
    private var list by mutableStateOf<PluginList?>(null)
    var installed by mutableStateOf(emptyList<Program>())
        private set
    var wanted by mutableStateOf(emptySet<String>())
        private set

    /** The user is asked whether this one may run. */
    var asking by mutableStateOf<Program?>(null)

    /** The last words of a running download. Null when there is none. */
    var progress by mutableStateOf<String?>(null)
        private set

    private val turns = Mutex()

    /** What has to run now, or null for nothing. */
    val running: ProgramSet?
        get() {
            val list = list ?: return null
            val folders = installed.filter { it.id in wanted }.map { it.entry.folder }
            return if (folders.isEmpty()) null else ProgramSet(list.program, list.storage, folders)
        }

    fun find(id: String) = installed.firstOrNull { it.id == id }

    fun start(wanted: Set<String>) {
        this.wanted = wanted
    }

    fun onConnected() {
        scope.launch {
            try {
                turns.withLock { read() }
            } catch (_: HostException) {
                // An older host has none of them. After a lost connection it is read again.
            }
        }
    }

    private suspend fun read() {
        val list = host.list()
        this.list = list
        installed = list.plugins.mapNotNull { entry ->
            try {
                Program(entry, readManifest(entry.manifest, entry.names))
            } catch (_: ExtensionProblem) {
                null
            }
        }.sortedBy { it.manifest.title.lowercase() }
        onChanged()
    }

    /** Installs the package in [file]. Its program is not turned on by that. Can throw [HostException]. */
    suspend fun install(file: File): Program? = turns.withLock {
        val entry = host.install { file.inputStream() }
        read()
        find(entry.id)
    }

    /** Uses the extension in [folder] from where it is, so that changes to it count at the next start. */
    fun link(folder: HostPath) = add { host.link(folder) }

    fun clone(address: String) {
        if (progress != null) {
            notices.show(Message(R.string.install_is_running))
            return
        }
        progress = ""
        add { host.clone(address) { line -> scope.launch { if (progress != null) progress = line } } }
            .invokeOnCompletion { scope.launch { progress = null } }
    }

    private fun add(work: suspend () -> PluginEntry) = scope.launch {
        try {
            val id = turns.withLock { work().id.also { read() } }
            if (id !in wanted) asking = find(id)
        } catch (error: HostException) {
            notices.show(Message(R.string.could_not_add_program, explain(error)))
        }
    }

    /** False when the host could not delete it. It is turned off in any case. */
    suspend fun remove(id: String): Boolean {
        turnOff(id)
        if (find(id) == null) return true
        return try {
            turns.withLock {
                host.remove(id)
                read()
            }
            true
        } catch (error: HostException) {
            val title = find(id)?.manifest?.title ?: id
            notices.show(Message(R.string.could_not_remove, title, explain(error)))
            false
        }
    }

    fun turnOn(id: String) = change(wanted + id)

    fun turnOff(id: String) = change(wanted - id)

    private fun change(wanted: Set<String>) {
        if (wanted == this.wanted) return
        this.wanted = wanted
        save(wanted)
        onChanged()
    }

    companion object {
        fun explain(error: HostException) = when (error.code) {
            "bad_extension" -> Message(R.string.program_is_broken, error.message.orEmpty())
            "git_failed", "credentials_needed", "tool_missing" -> SourceControl.explain(error)
            else -> Message.reason(error)
        }
    }
}
