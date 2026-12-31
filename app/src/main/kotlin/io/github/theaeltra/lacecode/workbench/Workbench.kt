package io.github.theaeltra.lacecode.workbench

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.annotation.StringRes
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.toArgb
import io.github.theaeltra.lacecode.BuildConfig
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.ChangedFile
import io.github.theaeltra.lacecode.agent.FileContext
import io.github.theaeltra.lacecode.agent.GitHubSite
import io.github.theaeltra.lacecode.agent.ModelService
import io.github.theaeltra.lacecode.agent.PromptContext
import io.github.theaeltra.lacecode.agent.TextContext
import io.github.theaeltra.lacecode.agent.fileUri
import io.github.theaeltra.lacecode.agent.isMarkdown
import io.github.theaeltra.lacecode.agent.withSkills
import io.github.theaeltra.lacecode.editor.Command
import io.github.theaeltra.lacecode.editor.EditorDocument
import io.github.theaeltra.lacecode.editor.EditorOptions
import io.github.theaeltra.lacecode.editor.EditorView
import io.github.theaeltra.lacecode.editor.KeyAction
import io.github.theaeltra.lacecode.editor.LineNote
import io.github.theaeltra.lacecode.editor.Outline
import io.github.theaeltra.lacecode.extension.ExtensionStore
import io.github.theaeltra.lacecode.extension.LanguageRules
import io.github.theaeltra.lacecode.extension.OpenVsx
import io.github.theaeltra.lacecode.extension.Snippet
import io.github.theaeltra.lacecode.extension.builtInSnippets
import io.github.theaeltra.lacecode.extension.snippetAtEnd
import io.github.theaeltra.lacecode.host.Connection
import io.github.theaeltra.lacecode.host.Expected
import io.github.theaeltra.lacecode.host.HostClient
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostMessages
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostState
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.language.Diagnostic
import io.github.theaeltra.lacecode.language.Span
import io.github.theaeltra.lacecode.settings.SettingValues
import io.github.theaeltra.lacecode.settings.Settings
import io.github.theaeltra.lacecode.settings.SettingsProblem
import io.github.theaeltra.lacecode.settings.readSettings
import io.github.theaeltra.lacecode.terminal.TerminalLink
import io.github.theaeltra.lacecode.terminal.TerminalScreen
import io.github.theaeltra.lacecode.terminal.TerminalSession
import io.github.theaeltra.lacecode.terminal.TerminalView
import io.github.theaeltra.lacecode.terminal.terminalPalette
import io.github.theaeltra.lacecode.theme.parseColor
import java.io.File
import java.io.IOException
import java.time.ZonedDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal enum class Page { Main, Connection, EditorTest, Settings, SettingsFile, Shortcuts, Licenses }

internal enum class SideView { Explorer, Search, SourceControl, Extensions, Panels }

/** Everything the user has open on the phone or on one server. Only for the main thread. */
internal class Workbench(
    private val context: Context,
    val host: HostClient,
    /** The server that [host] runs on, or null for the phone. */
    val server: String?,
    folder: File,
    val servers: Servers,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** One at a time, so that later writes win. */
    private val disk = Dispatchers.IO.limitedParallelism(1)
    private val storage = AppStorage(folder)
    private val switching = Mutex()

    val notices = Notices()
    val transfers = Transfers(context, scope, this)
    val agentWork = AgentWork(context, scope, this)
    var hostState by mutableStateOf(HostState())
        private set
    var state by mutableStateOf(AppState())
        private set
    var isLoaded by mutableStateOf(false)
        private set
    var project by mutableStateOf<Project?>(null)
        private set
    var browser by mutableStateOf<FolderBrowser?>(null)
        private set

    var page by mutableStateOf(Page.Main)
    var quick by mutableStateOf<QuickInput?>(null)
        private set

    /** Covers the editor. */
    var review by mutableStateOf<Review?>(null)
        private set

    /** The active file when [review] opened. The review ends when another one becomes active. */
    var reviewedFrom: OpenFile? = null
        private set

    /** On a phone the agent panel is hidden while a review that came from it is open. */
    private var returnsToAgents = false

    /** The website that the user is building. Covers the editor as well, and closes like a review. */
    val web = WebPreview(
        context = context,
        scope = scope,
        notices = notices,
        onShow = ::makeRoomForWeb,
        openOutside = { transfers.system?.openLink(it) },
    )

    /** `localhost` is this phone, so a server's websites cannot be shown. */
    val canShowWeb get() = project != null && server == null

    var isStatusOpen by mutableStateOf(false)
    var isAboutOpen by mutableStateOf(false)
    var isKeyRowOpen by mutableStateOf(false)
    var isAgentOpen by mutableStateOf(false)
    var isKeysOpen by mutableStateOf(false)
    var isCopilotOpen by mutableStateOf(false)

    var isSkillsOpen by mutableStateOf(false)
        private set
    private var skillsBefore: Pair<Boolean, Set<String>>? = null

    /** The service whose key is being entered. */
    var editedService by mutableStateOf<ModelService?>(null)

    /** The keys of the built-in agent. */
    val services = ModelServices(scope, disk, File(context.filesDir, "services"), KeystoreSeal()) {
        project?.agents?.onKeysChanged()
    }

    val copilot = CopilotAccount(
        scope = scope,
        services = services,
        github = GitHubSite(),
        host = host.copilot,
        io = Dispatchers.IO,
        onInstalled = { project?.agents?.onKeysChanged() },
        onRenewed = { project?.agents?.onKeysRenewed() },
    )

    val settings =
        UserSettings(scope, disk, File(context.filesDir, "settings.json"), notices) { onSettingsChanged() }
    private var editorOptions = EditorOptions()
    private var panelCommand = DEFAULT_PANEL_AGENT

    val themes = Themes(
        scope = scope,
        worker = Dispatchers.IO,
        notices = notices,
        readAsset = { path -> context.assets.open("themes/$path").use { it.readBytes().decodeToString() } },
        isSystemDark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES,
        onChosen = { settings.set(settingsOf(it)) },
    )
    val iconThemes = IconThemes(scope, Dispatchers.IO, notices) { settings.set(Settings.IconTheme, it.orEmpty()) }
    val languages = Languages(
        worker = Dispatchers.IO,
        builtIn = { language ->
            builtInSnippets(language) { context.assets.open(it).use { file -> file.readBytes().decodeToString() } }
        },
        onChanged = { readLanguage() },
    )
    val programs = Programs(
        scope = scope,
        host = host.plugins,
        notices = notices,
        save = { update { copy(programs = it) } },
        onChanged = { updatePrograms() },
    )
    val extensions = Extensions(
        scope = scope,
        worker = Dispatchers.IO,
        store = ExtensionStore(File(context.filesDir, "extensions")),
        registry = OpenVsx(),
        cache = context.cacheDir,
        notices = notices,
        themes = themes,
        iconThemes = iconThemes,
        languages = languages,
        programs = programs,
    )
    var isExtensionCloneOpen by mutableStateOf(false)

    var isTrustOpen by mutableStateOf(false)
    var isCloneOpen by mutableStateOf(false)
    var isServersOpen by mutableStateOf(false)
    var isSnippetsOpen by mutableStateOf(false)

    /** For the language of the shown file. */
    var snippets by mutableStateOf(emptyList<Snippet>())
        private set
    private var language = PLAIN_TEXT
    private var rules = LanguageRules()
    private var readingLanguage: Job? = null

    /** Set by the screen: the side bar has its own place instead of covering the editor. */
    var isWide = false

    /** Set by the screen: the agent panel has its own place too. */
    var hasRoom = false
    var isSideBarVisible by mutableStateOf(true)
        private set
    var isDrawerOpen by mutableStateOf(false)
        private set
    var sideView by mutableStateOf(SideView.Explorer)
        private set
    private var closingDrawer: Job? = null

    private var view: EditorView? = null
    private var shown: OpenFile? = null
    private var shownRevision = 0
    var isEditorFocused by mutableStateOf(false)
        private set

    private var terminalView: TerminalView? = null
    var isTerminalFocused by mutableStateOf(false)
        private set

    val find = Find(scope, notices) { view }
    private val gutter = Gutter(scope, staged = { project?.git?.staged(it) }, redraw = { view?.invalidate() })
    val caret = Caret(scope)
    val tools = LanguageTools(
        scope = scope,
        view = { view },
        file = { shown },
        project = { project },
        notices = notices,
        onFormatter = { settings.set(Settings.DefaultFormatter, it.id) },
        openAt = { path, line, column ->
            hideKeyboard()
            openAt(path, line, column)
        },
    )
    val suggestions = Suggestions(
        scope = scope,
        view = { view },
        file = { shown },
        servers = { project?.servers },
        language = { language },
        snippets = { snippets },
        isAutomatic = { settings.values[Settings.QuickSuggestions] },
        variables = ::variablesFor,
    )
    val rowKeys by derivedStateOf { parseRowKeys(settings.values[Settings.RowKeys]) }
    val shortcuts = UserShortcuts(scope, disk, File(context.filesDir, "keybindings.json"), notices)
    private val usualCommands: List<WorkbenchCommand> = commands(this)
    val commands: List<WorkbenchCommand> by derivedStateOf {
        usualCommands.map { it.with(shortcuts.bindings.of(it.id, it.shortcut)) }
    }
    private val terminalCommands by derivedStateOf { commands.filter { it.worksInTerminal } }

    /** Those of extensions that have a shortcut. The palette lists all of them by their own titles. */
    private val extensionCommands by derivedStateOf {
        val host = project?.extensionHost
        host?.commands.orEmpty().mapNotNull { command ->
            val shortcut = command.key?.let(::shortcutOf) ?: return@mapNotNull null
            WorkbenchCommand(
                id = command.id,
                title = R.string.extensions,
                shortcut = shortcut,
                isEnabled = { command.isEnabled },
                isInPalette = false,
            ) { host?.run(command.id) }
        }
    }
    val keys = Keys(
        commands = {
            when {
                page != Page.Main || browser != null || needsSetup -> emptyList()
                isTerminalFocused -> terminalCommands
                else -> commands + extensionCommands
            }
        },
        isEditing = { isEditorFocused && !isTerminalFocused },
        target = { if (isTerminalFocused) terminalView else view },
    )

    private var pageBefore = Page.Main

    fun openPage(page: Page) {
        hideKeyboard()
        closeDrawer()
        pageBefore = this.page
        this.page = page
    }

    /** Back to the settings when they led here, else to the workbench. */
    fun leavePage() {
        page = if (page != Page.Settings && pageBefore == Page.Settings) Page.Settings else Page.Main
        if (page == Page.Settings) pageBefore = Page.Main
    }

    val activeFile get() = project?.editors?.active
    val document get() = activeFile?.text as? EditorDocument

    val isConnected get() = hostState.connection is Connection.Connected
    val isConnecting get() = hostState.connection == Connection.Connecting

    /** The connected host, when an earlier version of the app started it. */
    val oldHost
        get() = (hostState.connection as? Connection.Connected)?.info?.takeIf { it.version != BuildConfig.VERSION_NAME }

    /** The process of the older host that the user wants to keep for now. */
    var keptHost by mutableStateOf<Long?>(null)

    /** Only until the first connection. Later a lost connection must not take the text away. */
    val needsSetup get() = !hostState.readyToConnect || (state.home == null && !isConnected)

    init {
        scope.launch {
            state = withContext(disk) { storage.load() }
            settings.start(withContext(disk) { storage.oldSettings() })
            editorOptions = optionsOf(settings.values)
            panelCommand = settings.values[Settings.AgentCommand]
            shortcuts.start()
            programs.start(state.programs)
            extensions.start()
            themes.start(settings.values.themes())
            iconThemes.take(settings.values.iconTheme())
            state.last?.let { open(it) }
            isLoaded = true
            var connection: Connection? = null
            host.state.collect {
                hostState = it
                val isNew = it.connection !== connection
                connection = it.connection
                if (isNew) (it.connection as? Connection.Connected)?.let(::onConnected)
            }
        }
        scope.launch {
            host.events.collect {
                if (it.name != "watch.changed") return@collect
                val changes = HostMessages.changes(it.data)
                project?.onChanges(changes)
                val local = project?.settingsFile
                if (local != null && (changes.rescan || changes.paths.any(local::isIn))) readProjectSettings()
                val review = review ?: return@collect
                val gitDir = project?.git?.repository?.gitDir
                val isAffected = changes.rescan || changes.paths.any {
                    review.path.isIn(it) || review is GitReview && gitDir != null && it.isIn(gitDir)
                }
                if (isAffected) review.load()
            }
        }
        agentWork.start()
    }

    private fun onConnected(connection: Connection.Connected) {
        val current = connection.info.home
        if (state.home != current) update { copy(home = current) }
        project?.onConnected()
        programs.onConnected()
        readProjectSettings()
        review?.load()
    }

    /** The few settings that a project may bring along. */
    private fun readProjectSettings() {
        val project = project ?: return
        scope.launch {
            val text = try {
                host.files.read(project.settingsFile, MAX_SETTINGS).bytes.decodeToString()
            } catch (error: HostException) {
                if (error.code == "disconnected") return@launch
                null
            }
            if (this@Workbench.project === project) settings.useProject(text)
        }
    }

    private fun onSettingsChanged() {
        val values = settings.values
        themes.take(values.themes())
        iconThemes.take(values.iconTheme())
        view?.fontSize = values[Settings.FontSize]
        view?.wrap = wraps
        terminalView?.fontSize = values[Settings.TerminalFontSize]
        val options = optionsOf(values)
        if (options != editorOptions) {
            editorOptions = options
            project?.editors?.open?.forEach { (it.text as? EditorDocument)?.setOptions(options) }
            view?.refresh()
        }
        val command = values[Settings.AgentCommand]
        if (command != panelCommand) {
            panelCommand = command
            project?.agents?.onAgentChosen()
        }
        project?.servers?.update()
        project?.extensionHost?.onSettings()
    }

    /** Lets the programs run that are turned on now. */
    private fun updatePrograms() {
        val project = project ?: return
        val wanted = programs.running
        if (project.extensionHost?.set == wanted) return
        project.useExtensions(
            wanted?.let {
                ExtensionHost(
                    set = it,
                    scope = scope,
                    servers = project.servers,
                    screen = screen,
                    notices = notices,
                    settings = { settings.both },
                    isLight = { themes.current.kind.isLight },
                ).apply { onLines = { path -> if (path == shown?.path) showNotes() } }
            },
        )
    }

    /** Draws what extensions say about the lines of the shown file. */
    private fun showNotes() {
        val colors = themes.current.colors
        val lines = shown?.let { project?.extensionHost?.lines?.get(it.path) }.orEmpty()
        view?.notes = lines.mapValues { (_, texts) ->
            texts.map { note ->
                val color = note.color?.let { if (it in colors.ids) colors[it] else parseColor(it) }
                LineNote(note.text, color?.toArgb(), note.isItalic)
            }
        }
    }

    /** Shows what extensions offer for the shown file, or for the selected one in the explorer. */
    fun openExtensionMenu(isInExplorer: Boolean) {
        val project = project ?: return
        val path = if (isInExplorer) project.explorer.selected ?: project.root else activeFile?.path ?: return
        val menu = if (isInExplorer) "explorer/context" else "editor/context"
        project.extensionHost?.openMenu(menu, HostText.display(path.name), path)
    }

    /** Whether programs of extensions may run in the open project. */
    val runsPrograms get() = isConnected && project?.let { state.trusts(it.root) } == true

    fun installNode() {
        project?.terminals?.openWith("pkg install -y nodejs")
    }

    fun linkExtension() = askForFolder(R.string.link_extension, R.string.use_folder) { programs.link(it) }

    private fun optionsOf(values: SettingValues) = EditorOptions(
        tab = values[Settings.TabSize],
        spaces = values[Settings.InsertSpaces],
        detect = values[Settings.DetectIndentation],
        autoClose = values[Settings.AutoClosingBrackets] == "always",
    )

    val wraps get() = settings.values[Settings.WordWrap] == "on"

    /** Long lists of models show the ones that were chosen last at the top. */
    fun onModelChosen(model: String) = update { copy(models = (listOf(model) + models).distinct().take(5)) }

    fun openSkills() {
        skillsBefore = state.hasSkills to state.skillsOff
        isSkillsOpen = true
    }

    fun useSkills(isOn: Boolean) = update { copy(hasSkills = isOn) }

    fun useSkill(name: String, isOn: Boolean) =
        update { copy(skillsOff = if (isOn) skillsOff - name else skillsOff + name) }

    /** The agent signs in again to learn of a change, so it is told once, at the end. */
    fun closeSkills() {
        isSkillsOpen = false
        if (skillsBefore != (state.hasSkills to state.skillsOff)) project?.agents?.onKeysChanged()
    }

    private fun update(change: AppState.() -> AppState) {
        val next = state.change()
        state = next
        scope.launch(disk) {
            try {
                storage.save(next)
            } catch (_: IOException) {
                // Recents and the like. The next change writes them again.
            }
        }
    }

    fun openFolder(root: HostPath) {
        scope.launch {
            if (open(root) && !isWide) isDrawerOpen = true
        }
    }

    suspend fun open(root: HostPath): Boolean = switching.withLock {
        if (project?.root == root) return@withLock true
        if (!leaveProject()) return@withLock false
        update { opened(root) }
        val files = withContext(disk) { storage.project(root) }
        project = Project(
            scope,
            root,
            host.files,
            host.terminals,
            host.textSearch,
            host.git,
            host.agents,
            host.languages,
            panelAgent = { settings.values[Settings.AgentCommand] },
            agentKeys = { services.secret()?.withSkills(state.hasSkills, state.skillsOff) },
            renewAgentKeys = copilot::renew,
            browse = { step ->
                if (canShowWeb) web.perform(step) else JSONObject().put("error", "Websites cannot be shown here.")
            },
            isTrusted = { state.trusts(root) },
            isConnected = { isConnected },
            settings = { settings.values },
            usesServers = { settings.values[Settings.LanguageServers] },
            processOfHost = { (hostState.connection as? Connection.Connected)?.info?.pid },
            languageOf = languages::languageOf,
            home = { state.home },
            storage = files,
            notices = notices,
            disk = disk,
            openText = ::openText,
            taskValues = { TaskValues(root, state.home, activeFile?.path, document?.caretLine ?: 1) },
            newGrid = { TerminalScreen(terminalPalette(themes.current.colors)) },
            onCopied = ::copyFromProgram,
        ).also {
            it.editors.capturePlace = ::capture
            it.git.onRefreshed = gutter::onRefreshed
            it.servers.onMarked = { file ->
                if (file === shown) {
                    view?.invalidate()
                    followCursor()
                }
            }
            it.start()
            if (isConnected) it.onConnected()
        }
        updatePrograms()
        if (isConnected) readProjectSettings()
        true
    }

    fun closeFolder() {
        scope.launch {
            switching.withLock {
                if (leaveProject()) update { copy(last = null) }
            }
        }
    }

    /** Ends everything here, so that another workbench can take over. False when unsaved text could not be kept. */
    suspend fun close(): Boolean = switching.withLock {
        if (!leaveProject()) return@withLock false
        closeBrowser()
        withContext(disk) {}
        agentWork.end()
        scope.cancel()
        true
    }

    private suspend fun leaveProject(): Boolean {
        val old = project ?: return true
        capture()
        if (!old.close()) {
            notices.show(Message(R.string.backup_failed))
            return false
        }
        find.close()
        tools.close()
        suggestions.hide()
        closeReview()
        web.forget()
        quick?.stop()
        quick = null
        view?.show(null, null)
        shown = null
        project = null
        settings.useProject(null)
        isDrawerOpen = false
        caret.update(null)
        return true
    }

    fun forget(root: HostPath) = update { copy(recents = recents - root) }

    fun openBrowser() {
        val home = state.home ?: return
        hideKeyboard()
        browser = FolderBrowser(scope, host.files, home, R.string.open_folder, R.string.open_here) { picked ->
            closeBrowser()
            update { copy(browsed = picked.parent ?: picked) }
            openFolder(picked)
        }.also { it.start(listOfNotNull(state.browsed, it.projects, home)) }
    }

    /** Asks where, then for a name, and opens the new folder. */
    fun newProject() {
        val home = state.home ?: return
        hideKeyboard()
        browser = FolderBrowser(
            scope,
            host.files,
            home,
            R.string.new_project,
            R.string.create_here,
            isNewProject = true,
        ) { created ->
            closeBrowser()
            // There is nothing in it yet that could run.
            update { copy(browsed = created.parent, trusted = trusted + created) }
            openFolder(created)
        }.also { it.start(listOf(it.projects, home)) }
    }

    /** Makes a folder with a small working extension, opens it, and offers to turn it on. */
    fun newExtension() {
        val home = state.home ?: return
        hideKeyboard()
        browser = FolderBrowser(
            scope,
            host.files,
            home,
            R.string.new_extension,
            R.string.create_here,
            isNewProject = true,
        ) { created ->
            closeBrowser()
            scope.launch {
                try {
                    val files = withContext(Dispatchers.IO) {
                        extensionFiles(created.name) { name ->
                            context.assets.open("extension/$name").use { it.readBytes().decodeToString() }
                        }
                    }
                    for ((name, text) in files) {
                        host.files.write(created.child(name), text.toByteArray(), Expected.Absent)
                    }
                } catch (error: HostException) {
                    notices.show(Message(R.string.could_not_add_program, Message.reason(error)))
                    return@launch
                }
                // Everything in it comes from the app.
                update { copy(browsed = created.parent, trusted = trusted + created) }
                openFolder(created)
                programs.link(created)
            }
        }.also { it.start(listOf(it.projects, home)) }
    }

    /** Lets Git and other tools work in [folder] and everything below it. */
    fun trust(folder: HostPath) {
        update { copy(trusted = trusted.filterNot { it.isIn(folder) }.toSet() + folder) }
        project?.git?.refresh()
        project?.servers?.update()
    }

    fun distrust(root: HostPath) {
        update { copy(trusted = trusted.filterNot { root.isIn(it) }.toSet(), restricted = restricted + root) }
        if (review is GitReview) closeReview()
        project?.git?.refresh()
        project?.servers?.update()
    }

    /** Hides the question about trust for this project. */
    fun keepRestricted(root: HostPath) = update { copy(restricted = restricted + root) }

    /** Asks where to put a copy of the repository at [address], and opens it. */
    fun clone(address: String) = askForFolder(R.string.clone_to, R.string.clone_here) { folder ->
        update { copy(browsed = folder) }
        transfers.clone(address, folder)
    }

    /** Hides the notice about shared storage for this project. */
    fun acceptSharedStorage(root: HostPath) = update { copy(accepted = accepted + root) }

    fun askForFolder(@StringRes title: Int, @StringRes confirm: Int, onPick: (HostPath) -> Unit) {
        val home = state.home ?: return
        hideKeyboard()
        browser = FolderBrowser(scope, host.files, home, title, confirm) { picked ->
            closeBrowser()
            onPick(picked)
        }.also { it.start(listOfNotNull(project?.explorer?.targetFolder(), state.browsed, it.projects, home)) }
    }

    /** Asks for a folder and moves [paths] there. */
    fun moveTo(paths: List<HostPath>) {
        val explorer = project?.explorer ?: return
        val home = state.home ?: return
        val first = paths.firstOrNull() ?: return
        browser = FolderBrowser(scope, host.files, home, R.string.move_to, R.string.move_here) { picked ->
            closeBrowser()
            explorer.transfer(paths, picked, isCopy = false)
        }.also { it.start(listOfNotNull(first.parent, explorer.root)) }
    }

    fun closeBrowser() {
        browser?.leave()
        browser = null
    }

    fun toggleSideBar() {
        when {
            isWide -> isSideBarVisible = !isSideBarVisible
            isDrawerOpen -> closeDrawer()
            else -> showSideBar()
        }
    }

    /** For the activity bar: a second tap on the same view hides it. */
    fun toggleSideView(view: SideView) {
        val isShown = if (isWide) isSideBarVisible else isDrawerOpen
        if (isShown && sideView == view) toggleSideBar() else showSideBar(view)
    }

    fun openSearch(isReplacing: Boolean) {
        val search = project?.search ?: return
        val selected = find.selectedText()
        showSideBar(SideView.Search)
        search.open(selected, isReplacing)
    }

    fun showSideBar(view: SideView = sideView) {
        sideView = view
        closingDrawer?.cancel()
        if (isWide) {
            isSideBarVisible = true
        } else {
            hideKeyboard()
            isDrawerOpen = true
        }
    }

    fun closeDrawer() {
        closingDrawer?.cancel()
        isDrawerOpen = false
    }

    /** Opens a file from the explorer. After one tap the drawer waits a moment, in case a second one follows. */
    fun openFile(path: HostPath, keep: Boolean) {
        closeReview()
        makeRoom()
        project?.editors?.open(path, keep)
        closingDrawer?.cancel()
        closingDrawer = scope.launch {
            if (!keep) delay(DOUBLE_TAP_MS)
            isDrawerOpen = false
        }
    }

    /** Opens a file and goes to [line] in it. Both numbers start at 1, 0 means none. */
    fun openAt(path: HostPath, line: Int, column: Int, keep: Boolean = line > 0) {
        val project = project ?: return
        if (project.terminals.height == PanelHeight.Full) project.terminals.height = PanelHeight.Half
        openFile(path, keep)
        goTo(line, column)
    }

    fun goTo(line: Int, column: Int) {
        if (line <= 0) return
        closeReview()
        activeFile?.isRendered = false
        activeFile?.target = LineTarget(line, column.coerceAtLeast(1))
        goToTarget()
    }

    /** Shows how the text of [file] differs from the version on disk. */
    fun compare(file: OpenFile) {
        val project = project ?: return
        hideKeyboard()
        closeDrawer()
        closeReview()
        if (project.terminals.height == PanelHeight.Full) project.terminals.height = PanelHeight.Half
        reviewedFrom = activeFile
        review = DiskReview(scope, file, project.editors).also { it.load() }
    }

    /** Shows what Git found in a file. The drawer waits a moment, in case a second tap follows. */
    fun review(change: Change) {
        val project = project ?: return
        hideKeyboard()
        closeReview()
        if (project.terminals.height == PanelHeight.Full) project.terminals.height = PanelHeight.Half
        reviewedFrom = activeFile
        review = GitReview(scope, project.git, change, host.files, project.editors, notices).also { it.load() }
        closingDrawer?.cancel()
        closingDrawer = scope.launch {
            delay(DOUBLE_TAP_MS)
            isDrawerOpen = false
        }
    }

    /** Shows what changed in a file during a turn of an agent. */
    fun reviewTurn(session: AgentSession, turn: Long, file: ChangedFile) {
        val project = project ?: return
        hideKeyboard()
        closeReview()
        if (project.terminals.height == PanelHeight.Full) project.terminals.height = PanelHeight.Half
        returnsToAgents = !hasRoom
        makeRoom()
        reviewedFrom = activeFile
        review = TurnReview(scope, project.agents, session, turn, file, host.files, project.editors, notices)
            .also { it.load() }
    }

    /** Compares the visible file with what Git has staged. */
    fun reviewShown() {
        val file = activeFile ?: return
        val git = project?.git ?: return
        if (git.repository == null) return
        val known = git.changes.firstOrNull { it.path == file.path && it.group != ChangeGroup.Staged }
        review(known ?: Change(file.path, null, 'M', ChangeGroup.Changes))
    }

    /** Closes the review and goes back to where it was opened. */
    fun leaveReview() {
        val returns = returnsToAgents
        closeReview()
        if (returns) project?.agents?.isOpen = true
    }

    fun closeReview() {
        returnsToAgents = false
        review?.stop()
        review = null
        reviewedFrom = null
        web.close()
    }

    /** Shows the website in the place of the editor. Without an [address] it is the last one. */
    fun openWeb(address: String? = null) {
        val project = project ?: return
        if (!canShowWeb) return
        hideKeyboard()
        closeDrawer()
        val returns = project.agents.isOpen && !hasRoom
        web.open(address)
        returnsToAgents = returns
        makeRoom()
    }

    /** An agent opens pages too, so the agent panel stays as it is. */
    private fun makeRoomForWeb() {
        val project = project ?: return
        if (!web.isOpen) {
            closeReview()
            reviewedFrom = activeFile
        }
        if (project.terminals.height == PanelHeight.Full) project.terminals.height = PanelHeight.Half
    }

    fun goBack() {
        project?.editors?.places?.back()?.let(::revisit)
    }

    fun goForward() {
        project?.editors?.places?.forward()?.let(::revisit)
    }

    /** A page stays a page. */
    private fun revisit(place: Place) {
        val isRendered = project?.editors?.open?.firstOrNull { it.path == place.path }?.isRendered == true
        openAt(place.path, place.line, place.column, keep = false)
        if (isRendered) activeFile?.takeIf { it.path == place.path }?.isRendered = true
    }

    val canPreview get() = activeFile?.let { it.text != null && isMarkdown(it.path.name) } == true

    /** Shows a Markdown file as a page, or its text again. */
    fun togglePreview() {
        val file = activeFile?.takeIf { canPreview } ?: return
        closeReview()
        file.isRendered = !file.isRendered
        if (!file.isRendered) return
        find.close()
        suggestions.hide()
        hideKeyboard()
    }

    fun openFind(isReplacing: Boolean) {
        activeFile?.isRendered = false
        find.open(isReplacing)
    }

    /** Follows a link in the page of a Markdown file. [path] is absolute. Another such file is shown as a page too. */
    fun openFromPage(path: HostPath, line: Int, column: Int) {
        scope.launch {
            val exists = try {
                host.files.isFile(path)
            } catch (error: HostException) {
                notices.show(Message.reason(error))
                return@launch
            }
            if (!exists) {
                notices.show(Message(R.string.link_leads_nowhere, HostText.display(path.text)))
                return@launch
            }
            openAt(path, line, column, keep = true)
            if (line <= 0 && isMarkdown(path.name)) activeFile?.takeIf { it.path == path }?.isRendered = true
        }
    }

    private var isQuickFromTerminal = false

    /** [start] can be `>` for commands, `@` for symbols, or `:` for a line. */
    fun openQuick(start: String) {
        if (quick == null) isQuickFromTerminal = isTerminalFocused
        quick?.stop()
        val editors = project?.editors
        val recent = editors?.recent.orEmpty().filter { it != editors?.active?.path }
        quick = QuickInput(scope, host.search, project?.root, recent, start) {
            document?.outline() ?: Outline(emptyList(), -1)
        }
    }

    fun closeQuick() {
        val quick = quick ?: return
        quick.stop()
        this.quick = null
        (if (isQuickFromTerminal) terminalView else view)?.requestFocus()
    }

    /** Shows [file] in [view]. Called whenever one of them may have changed. */
    fun show(view: EditorView, file: OpenFile?) {
        if (this.view !== view) attach(view)
        view.wrap = wraps
        val text = file?.text as? EditorDocument
        if (file !== shown || view.document !== text) {
            capture()
            shown = file
            shownRevision = file?.revision ?: 0
            view.show(text, file?.place)
            showNotes()
            suggestions.hide()
            find.onChanged()
            gutter.onChanged(file)
            readLanguage()
        } else if (file != null && file.revision != shownRevision) {
            shownRevision = file.revision
            view.refresh()
        }
        goToTarget()
        followCursor()
    }

    /** Reads what extensions say about the language of the shown file. Until then Lace's own rules apply. */
    private fun readLanguage() {
        readingLanguage?.cancel()
        snippets = emptyList()
        rules = LanguageRules()
        val file = shown ?: return
        val text = file.text as? EditorDocument ?: return
        val id = languages.languageOf(file.path.name) ?: PLAIN_TEXT
        language = id
        readingLanguage = scope.launch {
            val parts = languages.parts(id)
            if (shown !== file || file.text !== text) return@launch
            text.setSyntax(parts.rules.json())
            rules = parts.rules
            snippets = parts.snippets
        }
    }

    /** Replaces the word before the cursor by its snippet, if it is a prefix. */
    private fun expandSnippet(): Boolean {
        val text = view?.document?.takeIf { it === shown?.text } ?: return false
        if (snippets.isEmpty() || settings.values[Settings.TabCompletion] == "off") return false
        val line = text.textBefore(MAX_PREFIX).substringAfterLast('\n')
        val (snippet, prefix) = snippetAtEnd(line, snippets) ?: return false
        insert(snippet, prefix)
        return true
    }

    fun insertSnippet(snippet: Snippet) {
        insert(snippet, prefix = "")
        view?.showKeyboard()
    }

    private fun insert(snippet: Snippet, prefix: String) {
        val view = view ?: return
        val text = view.document?.takeIf { it === shown?.text } ?: return
        val variables = variablesFor(snippet.body, prefix)
        view.edit(follow = true) {
            text.insertSnippet(snippet.body, prefix.codePointCount(0, prefix.length), variables.toString())
        }
    }

    /** What the variables of a snippet stand for here. [prefix] before the cursor goes away. */
    private fun variablesFor(body: String, prefix: String): JSONObject {
        val file = shown ?: return JSONObject()
        val text = view?.document?.takeIf { it === file.text } ?: return JSONObject()
        val root = project?.root ?: return JSONObject()
        val place = SnippetPlace(
            root = root,
            file = file.path,
            line = text.caretLine,
            selected = text.selectedText(),
            before = text.textBefore(MAX_LINE).removeSuffix(prefix),
            after = text.textAfter(MAX_LINE),
            language = language,
            rules = rules,
        )
        val variables = JSONObject(snippetVariables(place, ZonedDateTime.now()))
        if ("CLIPBOARD" in body) variables.put("CLIPBOARD", clipboardText())
        return variables
    }

    private fun clipboardText() = context.getSystemService(ClipboardManager::class.java).primaryClip
        ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()

    private fun followCursor() {
        val file = shown
        val document = view?.document?.takeIf { it === file?.text }
        caret.update(document)
        tools.follow()
        project?.extensionHost?.follow(file?.path?.takeIf { document != null }, document)
        // While another file is on its way, the old one is still shown.
        if (file == null || document == null || file !== activeFile || file.target != null) return
        project?.editors?.places?.visit(Place(file.path, document.caretLine, document.caretCharacter))
    }

    private fun goToTarget() {
        val view = view ?: return
        val file = shown ?: return
        val target = file.target ?: return
        if (view.document == null || view.document !== file.text) return
        file.target = null
        view.goTo(target.line, target.column)
    }

    private fun attach(view: EditorView) {
        capture()
        this.view = view
        shown = null
        view.onChanged = {
            shown?.let { if (view.document === it.text) project?.editors?.onChanged(it) }
            find.onChanged()
            gutter.onChanged(shown)
            followCursor()
            suggestions.onChanged()
        }
        view.onChangeTapped = ::reviewShown
        view.fontSize = settings.values[Settings.FontSize]
        view.onZoomed = { settings.set(Settings.FontSize, it) }
        view.onAskAgent = ::askAgent
        view.onStyled = ::followCursor
        view.interceptText = { keys.interceptText(it) || suggestions.onText(it) }
        view.interceptKey = suggestions::onKey
        view.onMoved = suggestions::place
        view.onLanguageItem = tools::onMenuItem
        view.interceptEscape = { find.isOpen.also { if (it) find.close() } }
        view.addsCursor = keys::takeAlt
        view.expandSnippet = ::expandSnippet
        view.onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
            isEditorFocused = hasFocus
            if (!hasFocus) suggestions.hide()
        }
    }

    /** Remembers where the visible file is scrolled to. */
    private fun capture() {
        val view = view ?: return
        val file = shown ?: return
        if (view.document != null && view.document === file.text) file.place = view.place
    }

    fun release(view: EditorView) {
        if (this.view !== view) return
        capture()
        suggestions.hide()
        this.view = null
        shown = null
        isEditorFocused = false
    }

    /** Shows [session] in [view]. Called whenever one of them may have changed. */
    fun showTerminal(view: TerminalView, session: TerminalSession?) {
        if (terminalView !== view) {
            terminalView = view
            view.fontSize = settings.values[Settings.TerminalFontSize]
            view.onZoomed = { settings.set(Settings.TerminalFontSize, it) }
            view.interceptText = keys::interceptText
            view.onLink = ::openLink
            view.onAskAgent = ::askAgentAboutTerminal
            view.onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus -> isTerminalFocused = hasFocus }
        }
        if (view.session === session) return
        view.show(session)
        if (session != null) view.requestFocus()
    }

    fun releaseTerminal(view: TerminalView) {
        view.show(null)
        if (terminalView !== view) return
        terminalView = null
        isTerminalFocused = false
    }

    fun togglePanel() {
        val terminals = project?.terminals ?: return
        if (terminals.height == PanelHeight.Closed) terminals.show() else closePanel()
    }

    /** Goes to the terminal, or closes it when the user is already there. */
    fun toggleTerminal() {
        val terminals = project?.terminals ?: return
        val view = terminalView
        when {
            terminals.height == PanelHeight.Closed -> terminals.show()
            view != null && !isTerminalFocused -> view.requestFocus()
            else -> closePanel()
        }
    }

    fun closePanel() {
        if (isTerminalFocused) hideKeyboard()
        project?.terminals?.height = PanelHeight.Closed
        view?.requestFocus()
    }

    val hasEditorSelection get() = document?.hasSelection == true

    val hasTerminalSelection get() = terminalView?.screen?.hasSelection == true

    /** Attaches the selection, or else the file, to the next message for the agent. Nothing is sent yet. */
    fun askAgent() {
        if (hasEditorSelection) askAgentAboutSelection() else askAgentAboutFile()
    }

    fun askAgentAboutFile() {
        activeFile?.let { attachForAgent(FileContext(it.path)) }
    }

    fun askAgentAboutSelection() {
        val file = activeFile ?: return
        val document = document?.takeIf { it.hasSelection } ?: return
        val text = document.selectedText()
        var name = HostText.display(file.path.name)
        var uri = fileUri(file.path)
        if (document.cursorCount == 1) {
            val breaks = text.count { it == '\n' }
            val first = if (document.head > document.anchor) document.caretLine - breaks else document.caretLine
            val last = first + if (text.endsWith('\n')) breaks - 1 else breaks
            name += if (last > first) ":$first-$last" else ":$first"
            uri += if (last > first) "#L$first-L$last" else "#L$first"
        }
        attachTextForAgent(name, uri, text)
    }

    fun askAgentAboutProblem(path: HostPath, problem: Diagnostic) {
        val line = problem.span.start.line + 1
        attachTextForAgent("${HostText.display(path.name)}:$line", "${fileUri(path)}#L$line", described(problem))
    }

    val activeProblems: List<Diagnostic>
        get() = activeFile?.let { project?.servers?.problems(it) }.orEmpty()

    fun askAgentAboutProblems() {
        val path = activeFile?.path ?: return
        val problems = activeProblems.sortedBy { it.span.start.line }
        val text = problems.joinToString("\n") { "Line ${it.span.start.line + 1}: ${described(it)}" }
        val name = context.getString(R.string.problems_of, HostText.display(path.name))
        if (text.isNotEmpty()) attachTextForAgent(name, "${fileUri(path)}#problems", text)
    }

    private fun described(problem: Diagnostic): String {
        val source = listOfNotNull(problem.source, problem.code).joinToString(" ")
        return "${problem.severity}: ${problem.message}" + if (source.isEmpty()) "" else " ($source)"
    }

    /** The app came to the screen or left it. */
    fun onVisible(isVisible: Boolean) {
        val servers = project?.servers ?: return
        if (isVisible) servers.onBack() else servers.onAway()
    }

    fun askAgentAboutTerminal() {
        val screen = terminalView?.screen?.takeIf { it.hasSelection } ?: return
        attachTextForAgent(context.getString(R.string.terminal_output), "terminal:///output", screen.selectedText())
    }

    fun onExtensionPicked(uri: Uri?) {
        if (uri == null) return
        scope.launch { extensions.install(withContext(Dispatchers.IO) { sharedFile(context.contentResolver, uri) }) }
    }

    fun onImagesPicked(uris: List<Uri>) {
        val agents = project?.agents ?: return
        scope.launch {
            for (uri in uris) {
                try {
                    agents.attach(withContext(Dispatchers.IO) { readImage(context.contentResolver, uri) })
                } catch (_: IOException) {
                    notices.show(Message(R.string.could_not_read_image))
                }
            }
        }
    }

    private fun attachTextForAgent(name: String, uri: String, text: String) {
        if (text.length > MAX_CONTEXT) {
            notices.show(Message(R.string.context_too_long))
        } else {
            attachForAgent(TextContext(name, uri, text))
        }
    }

    private fun attachForAgent(item: PromptContext) {
        val agents = project?.agents ?: return
        agents.attach(item)
        if (agents.isOpen) return
        closeDrawer()
        hideKeyboard()
        agents.isOpen = true
    }

    /** Shows the agent panel, or closes it. */
    fun toggleAgents() {
        val agents = project?.agents ?: return
        closeDrawer()
        hideKeyboard()
        agents.isOpen = !agents.isOpen
    }

    /** Opens a conversation from a notification. The app may still be starting. */
    fun showAgent(id: String?) {
        scope.launch {
            val agents = withTimeoutOrNull(START_MS) {
                snapshotFlow {
                    project?.agents?.takeIf { agents -> id == null || agents.sessions.any { it.id == id } }
                }.filterNotNull().first()
            } ?: return@launch
            page = Page.Main
            closeDrawer()
            hideKeyboard()
            agents.sessions.firstOrNull { it.id == id }?.let(agents::open)
            agents.isOpen = true
        }
    }

    /** Only when an agent starts to work, because that is what the notifications are for. */
    fun askToNotify() {
        if (state.askedToNotify || AgentWork.mayNotify(context)) return
        val system = transfers.system ?: return
        update { copy(askedToNotify = true) }
        system.askNotifications()
    }

    /** Runs the agent's own interface in a terminal. */
    fun openAgent() {
        closeDrawer()
        makeRoom()
        val height = if (isWide) PanelHeight.Half else PanelHeight.Full
        project?.terminals?.openAgent(settings.values[Settings.TerminalAgent], height)
    }

    /** [command] is null for the usual one. */
    fun chooseAgent(command: String?) = settings.set(Settings.TerminalAgent, command)

    /** The same for the agent of the panel. It counts from the next session on. */
    fun choosePanelAgent(command: String?) = settings.set(Settings.AgentCommand, command)

    fun showTerminalKeyboard() {
        terminalView?.showKeyboard()
    }

    fun pasteInTerminal(text: String) {
        terminalView?.pasteNow(text)
    }

    /** On a phone the agent panel covers everything else. */
    private fun makeRoom() {
        if (!hasRoom) project?.agents?.isOpen = false
    }

    fun openLinkOfAgent(link: TerminalLink) = openLink(link) {
        notices.show(Message(R.string.link_leads_nowhere, (link as? TerminalLink.File)?.path.orEmpty()))
    }

    fun refuseLink(address: String) = notices.show(Message(R.string.link_not_supported, address))

    /** Runs [onMissing] when a file link leads nowhere. */
    private fun openLink(link: TerminalLink, onMissing: () -> Unit) {
        when (link) {
            // The address is shown first, because a program can write anything there.
            is TerminalLink.Url -> notices.show(
                Message(R.string.link_to, link.url),
                NoticeAction(R.string.open_link) {
                    if (canShowWeb && isLocal(link.url)) openWeb(link.url) else transfers.system?.openLink(link.url)
                },
            )
            is TerminalLink.File -> scope.launch {
                val project = project ?: return@launch
                val path = locate(link.path, project)
                if (path == null) {
                    onMissing()
                    return@launch
                }
                hideKeyboard()
                openAt(path, link.line, link.column, keep = true)
            }
        }
    }

    private suspend fun locate(text: String, project: Project): HostPath? {
        val folders = listOfNotNull(project.terminals.active?.directory, project.root).distinct()
        return try {
            linkedPaths(text, folders, state.home).firstOrNull { host.files.isFile(it) }
        } catch (_: HostException) {
            null
        }
    }

    /** What the programs of extensions can do on the screen. */
    private val screen = object : ExtensionScreen {
        override suspend fun show(path: HostPath, span: Span?, keep: Boolean): Boolean {
            hideKeyboard()
            openAt(path, span?.let { it.start.line + 1 } ?: 0, span?.let { it.start.character + 1 } ?: 0, keep)
            val isOpen = withTimeoutOrNull(OPENING_MS) {
                snapshotFlow { activeFile?.takeIf { it.path == path }?.text }.filterNotNull().first()
            } != null
            if (isOpen && span != null && span.start != span.end) {
                delay(DOUBLE_TAP_MS)
                select(path, span)
            }
            return isOpen
        }

        override fun select(path: HostPath, span: Span) {
            val view = view ?: return
            val document = view.document?.takeIf { it === shown?.text && shown?.path == path } ?: return
            view.edit(follow = true) { document.select(document.atPoint(span.start), document.atPoint(span.end)) }
        }

        override suspend fun save(path: HostPath): Boolean {
            val editors = project?.editors ?: return false
            val file = editors.open.firstOrNull { it.path == path } ?: return false
            return !file.isDirty || editors.save(file)
        }

        override fun insertSnippet(path: HostPath, span: Span?, body: String): Boolean {
            val view = view ?: return false
            val document = view.document?.takeIf { it === shown?.text && shown?.path == path } ?: return false
            val from = span?.let { document.atPoint(it.start) } ?: minOf(document.anchor, document.head)
            val to = span?.let { document.atPoint(it.end) } ?: maxOf(document.anchor, document.head)
            view.edit(follow = true) {
                document.complete(from, to, body, isSnippet = true, edits = null, variables = variablesFor(body, ""))
            }
            return true
        }

        override suspend fun changeSetting(
            key: String,
            value: Any?,
            language: String?,
            isForProject: Boolean,
        ): String? {
            if (!isForProject) return settings.change(key, value, language)
            val file = project?.settingsFile ?: return "no project is open"
            return try {
                val found = try {
                    host.files.read(file, MAX_SETTINGS)
                } catch (error: HostException) {
                    if (error.code != "not_found") throw error
                    null
                }
                val text = found?.bytes?.decodeToString() ?: "{\n}\n"
                val changed = withAny(text, readSettings(text), key, value, language)
                val folder = file.parent
                if (found == null && folder != null) {
                    try {
                        host.files.createFolder(folder)
                    } catch (error: HostException) {
                        if (error.code != "exists") throw error
                    }
                }
                val expected = found?.let { Expected.Version(it.version) } ?: Expected.Absent
                host.files.write(file, changed.toByteArray(), expected)
                readProjectSettings()
                null
            } catch (error: SettingsProblem) {
                error.message.orEmpty()
            } catch (error: HostException) {
                error.message.orEmpty()
            }
        }

        override fun clipboard() = clipboardText()

        override fun putOnClipboard(text: String) = this@Workbench.putOnClipboard(text)

        override fun openLink(address: String): Boolean {
            if (!address.startsWith("https://") && !address.startsWith("http://")) return false
            openLink(TerminalLink.Url(address)) {}
            return true
        }

        override fun runInTerminal(id: String, name: String, folder: HostPath?, line: String) {
            val terminals = project?.terminals ?: return
            val place = folder?.takeIf { it != project?.root }?.let { "cd -- ${quote(it.text)} && " }.orEmpty()
            terminals.runTask(name, "extension:$id", place + line)
        }

        override fun run(command: String): Boolean {
            val found = usualCommands.firstOrNull { it.id == command } ?: return false
            if (found.isEnabled()) found.run()
            return true
        }
    }

    fun runMenuItem(id: Int) {
        view?.runMenuItem(id)
    }

    fun runInEditor(command: Command) {
        view?.run(KeyAction.Run(command))
    }

    /** [keys] is null for the usual ones. */
    fun setKeyRow(isShown: Boolean, keys: String?) =
        settings.set(listOf(Settings.ShowsKeyRow to isShown, Settings.RowKeys to keys))

    fun toggleWrap() = settings.set(Settings.WordWrap, if (wraps) "off" else "on")

    fun hideKeyboard() {
        val view: View = (if (isTerminalFocused) terminalView else view) ?: view ?: terminalView ?: return
        context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(view.windowToken, 0)
    }

    fun copyPath(path: HostPath) = copyText(path.display(null))

    fun copyRelativePath(path: HostPath) {
        val root = project?.root ?: return
        copyText(path.relativeTo(root))
    }

    fun copyText(text: String) {
        putOnClipboard(text)
        notices.show(Message(R.string.copied, text))
    }

    /** The user did not ask for this, so he is told. */
    private fun copyFromProgram(text: String) {
        putOnClipboard(text)
        notices.show(Message(R.string.terminal_copied))
    }

    private fun putOnClipboard(text: String) {
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText(context.getString(R.string.app_name), text))
    }

    /** Stores unsaved text at once. The process may end soon. */
    fun flush() {
        capture()
        project?.editors?.flush()
    }

    private suspend fun openText(content: ByteArray, name: String): EditorDocument? {
        var opened: EditorDocument? = null
        try {
            withContext(NonCancellable + Dispatchers.Default) { opened = EditorDocument.open(content, name) }
            currentCoroutineContext().ensureActive()
        } catch (cancelled: CancellationException) {
            opened?.close()
            throw cancelled
        }
        opened?.setOptions(editorOptions)
        return opened
    }

    private companion object {
        const val MAX_SETTINGS = 1_000_000L
        const val DOUBLE_TAP_MS = 250L

        /** How long the program of an extension waits for a file that it opens. */
        const val OPENING_MS = 10_000L

        /** How long a notification waits for the app to start and connect. */
        const val START_MS = 30_000L

        /** Characters before the cursor that can be the prefix of a snippet. */
        const val MAX_PREFIX = 100

        /** Characters around the cursor that the variables of a snippet see. */
        const val MAX_LINE = 2_000

        /** Characters of attached text. */
        const val MAX_CONTEXT = 100_000
    }
}
