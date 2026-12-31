package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.editor.EditedText
import io.github.theaeltra.lacecode.host.Changes
import io.github.theaeltra.lacecode.host.HostAgents
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostFiles
import io.github.theaeltra.lacecode.host.HostGit
import io.github.theaeltra.lacecode.host.HostLanguages
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostTerminals
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.host.HostTextSearch
import io.github.theaeltra.lacecode.settings.SettingValues
import io.github.theaeltra.lacecode.terminal.TerminalGrid
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** An open folder. Only for the main thread. */
internal class Project(
    parent: CoroutineScope,
    val root: HostPath,
    val files: HostFiles,
    hostTerminals: HostTerminals,
    textSearch: HostTextSearch,
    hostGit: HostGit,
    hostAgents: HostAgents,
    hostLanguages: HostLanguages,
    /** The command of the agent in the panel. */
    panelAgent: () -> String,
    agentKeys: suspend () -> JSONObject?,
    renewAgentKeys: suspend (Boolean) -> Unit,
    browse: suspend (JSONObject) -> JSONObject,
    isTrusted: () -> Boolean,
    isConnected: () -> Boolean,
    settings: () -> SettingValues,
    /** Whether the user wants language servers. */
    usesServers: () -> Boolean,
    processOfHost: () -> Long?,
    languageOf: (fileName: String) -> String?,
    /** The home folder of Termux, once it is known. */
    private val home: () -> HostPath?,
    private val storage: ProjectStorage,
    notices: Notices,
    private val disk: CoroutineContext,
    openText: suspend (ByteArray, String) -> EditedText?,
    taskValues: () -> TaskValues,
    newGrid: () -> TerminalGrid,
    onCopied: (String) -> Unit,
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext.job))

    val name = HostText.display(root.name)
    val editors = Editors(scope, files, storage, notices, disk, openText)
    val explorer = Explorer(scope, files, root, editors, notices)
    val search = ProjectSearch(scope, root, textSearch, editors, notices)
    val terminals = Terminals(scope, hostTerminals, root, notices, newGrid, onCopied)
    val git = SourceControl(
        scope,
        root,
        hostGit,
        files,
        editors,
        notices,
        isTrusted,
        onTreeChanged = explorer::refresh,
        openTerminal = terminals::openWith,
    )
    val tasks = Tasks(scope, root, files, editors, terminals, storage, disk, notices, isTrusted, taskValues)
    val agents = Agents(
        scope,
        hostAgents,
        root,
        files,
        editors,
        notices,
        isTrusted,
        panelAgent,
        openTerminal = terminals::openWith,
        secret = agentKeys,
        renewKeys = renewAgentKeys,
        browse = browse,
        onTerminals = terminals::onAgentTerminals,
    )
    val servers = LanguageServers(
        scope,
        hostLanguages,
        root,
        editors,
        isAllowed = { isTrusted() && isConnected() },
        processOfHost = processOfHost,
        languageOf = languageOf,
        findPackage = { names -> findPackage(names) },
        usesKnown = usesServers,
    )
    val edits = LanguageEdits(scope, root, files, editors, notices, servers::told)
    val tidying = Tidying(ServerTidiers(servers), settings, editors::onReplaced)

    private suspend fun findPackage(names: List<String>): HostPath? {
        val packages = home()?.parent?.let { HostPath("${it.text}/usr/lib/node_modules") } ?: return null
        return names.map { HostPath("${packages.text}/$it") }.firstOrNull {
            try {
                files.isFile(it)
            } catch (_: HostException) {
                false
            }
        }
    }

    /** Only settings that start no program are taken from here. */
    val settingsFile = root.child(".vscode").child("settings.json")

    init {
        editors.onTabsChanged = {
            explorer.follow()
            servers.update()
        }
        editors.onLoaded = servers::update
        editors.onEdited = servers::onEdited
        editors.onSaved = servers::onSaved
        editors.beforeSave = tidying::beforeSave
        servers.onEdit = edits::apply
        editors.expanded = { explorer.expanded }
        explorer.alsoWatched = { git.watched() + listOfNotNull(settingsFile.parent) }
        git.onRepositoryMoved = explorer::follow
        terminals.onReveal = { agents.isOpen = false }
    }

    fun start() {
        tasks.start()
        scope.launch {
            val session = withContext(disk) { storage.session() }
            explorer.restore(session.expanded)
            editors.restore(session)
        }
    }

    /** Runs the programs of the extensions that are turned on. */
    var extensionHost by mutableStateOf<ExtensionHost?>(null)
        private set

    fun useExtensions(host: ExtensionHost?) {
        extensionHost?.stop()
        extensionHost = host
        servers.guest = host
        servers.update()
    }

    fun onConnected() {
        explorer.onConnected()
        editors.onConnected()
        terminals.onConnected()
        agents.onConnected()
        servers.update()
        git.refresh()
    }

    fun onChanges(changes: Changes) {
        explorer.changed(changes)
        git.onChanges(changes)
    }

    /**
     * False when unsaved text could not be stored. The project stays open then. Programs in the terminals run on and
     * are found again when the folder is opened.
     */
    suspend fun close(): Boolean {
        if (!editors.flushNow()) return false
        editors.closeAll()
        terminals.detachAll()
        scope.cancel()
        return true
    }
}
