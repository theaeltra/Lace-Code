package io.github.theaeltra.lacecode.workbench

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.annotation.StringRes
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.editor.Command
import io.github.theaeltra.lacecode.editor.EditorDocument
import io.github.theaeltra.lacecode.editor.EditorView
import io.github.theaeltra.lacecode.editor.KeyAction
import io.github.theaeltra.lacecode.host.Connection
import io.github.theaeltra.lacecode.host.HostClient
import io.github.theaeltra.lacecode.host.HostMessages
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostState
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class Page { Main, Connection, EditorTest }

/** Everything the user has open. It lives as long as the process. Only for the main thread. */
internal class Workbench(private val context: Context, val host: HostClient) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** One at a time, so that later writes win. */
    private val disk = Dispatchers.IO.limitedParallelism(1)
    private val storage = AppStorage(context.filesDir)
    private val switching = Mutex()

    val notices = Notices()
    val transfers = Transfers(context, scope, this)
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
    var isPaletteOpen by mutableStateOf(false)
    var isStatusOpen by mutableStateOf(false)
    var isAboutOpen by mutableStateOf(false)
    var isKeyRowOpen by mutableStateOf(false)

    /** Set by the screen: the side bar has its own place instead of covering the editor. */
    var isWide = false
    var isSideBarVisible by mutableStateOf(true)
        private set
    var isDrawerOpen by mutableStateOf(false)
        private set
    private var closingDrawer: Job? = null

    private var view: EditorView? = null
    private var shown: OpenFile? = null
    private var shownRevision = 0
    var isEditorFocused by mutableStateOf(false)
        private set

    val find = Find(scope, notices) { view }
    val rowKeys by derivedStateOf { parseRowKeys(state.keyRow ?: DEFAULT_ROW_KEYS) }
    val commands: List<WorkbenchCommand> = commands(this)
    val keys = Keys(
        commands = { if (page == Page.Main && browser == null && !needsSetup) commands else emptyList() },
        view = { view },
    )

    val activeFile get() = project?.editors?.active
    val document get() = activeFile?.text as? EditorDocument

    val isConnected get() = hostState.connection is Connection.Connected
    val isConnecting get() = hostState.connection == Connection.Connecting

    /** Only until the first connection. Later a lost connection must not take the text away. */
    val needsSetup get() = !hostState.readyToConnect || (state.home == null && !isConnected)

    init {
        scope.launch {
            state = withContext(disk) { storage.load() }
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
                if (it.name == "watch.changed") project?.onChanges(HostMessages.changes(it.data))
            }
        }
    }

    private fun onConnected(connection: Connection.Connected) {
        val current = connection.info.home
        if (state.home != current) update { copy(home = current) }
        project?.onConnected()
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
        project = Project(scope, root, host.files, files, notices, disk, ::openText).also {
            it.editors.capturePlace = ::capture
            it.start()
            if (isConnected) it.onConnected()
        }
        true
    }

    fun closeFolder() {
        scope.launch {
            switching.withLock {
                if (leaveProject()) update { copy(last = null) }
            }
        }
    }

    private suspend fun leaveProject(): Boolean {
        val old = project ?: return true
        capture()
        if (!old.close()) {
            notices.show(Message(R.string.backup_failed))
            return false
        }
        find.close()
        view?.show(null, null)
        shown = null
        project = null
        isDrawerOpen = false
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
            update { copy(browsed = created.parent) }
            openFolder(created)
        }.also { it.start(listOf(it.projects, home)) }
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

    fun showSideBar() {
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
        project?.editors?.open(path, keep)
        closingDrawer?.cancel()
        closingDrawer = scope.launch {
            if (!keep) delay(DOUBLE_TAP_MS)
            isDrawerOpen = false
        }
    }

    /** Shows [file] in [view]. Called whenever one of them may have changed. */
    fun show(view: EditorView, file: OpenFile?) {
        if (this.view !== view) attach(view)
        view.wrap = state.wrap
        val text = file?.text as? EditorDocument
        if (file !== shown || view.document !== text) {
            capture()
            shown = file
            shownRevision = file?.revision ?: 0
            view.show(text, file?.place)
            find.onChanged()
        } else if (file != null && file.revision != shownRevision) {
            shownRevision = file.revision
            view.refresh()
        }
    }

    private fun attach(view: EditorView) {
        capture()
        this.view = view
        shown = null
        view.onChanged = {
            shown?.let { if (view.document === it.text) project?.editors?.onChanged(it) }
            find.onChanged()
        }
        view.interceptText = keys::interceptText
        view.interceptEscape = { find.isOpen.also { if (it) find.close() } }
        view.addsCursor = keys::takeAlt
        view.onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus -> isEditorFocused = hasFocus }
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
        this.view = null
        shown = null
        isEditorFocused = false
    }

    fun runMenuItem(id: Int) {
        view?.runMenuItem(id)
    }

    fun runInEditor(command: Command) {
        view?.run(KeyAction.Run(command))
    }

    /** [keys] is null for the usual ones. */
    fun setKeyRow(isShown: Boolean, keys: String?) = update { copy(showsKeyRow = isShown, keyRow = keys) }

    fun toggleWrap() {
        update { copy(wrap = !wrap) }
        view?.wrap = state.wrap
    }

    fun hideKeyboard() {
        val view = view ?: return
        context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(view.windowToken, 0)
    }

    fun copyPath(path: HostPath) = copyText(path.display(null))

    fun copyRelativePath(path: HostPath) {
        val root = project?.root ?: return
        copyText(path.relativeTo(root))
    }

    private fun copyText(text: String) {
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText(context.getString(R.string.app_name), text))
        notices.show(Message(R.string.copied, text))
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
        return opened
    }

    private companion object {
        const val DOUBLE_TAP_MS = 250L
    }
}
