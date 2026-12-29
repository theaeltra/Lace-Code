package io.github.theaeltra.lacecode.workbench

import androidx.annotation.StringRes
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.Changes
import io.github.theaeltra.lacecode.host.Discarded
import io.github.theaeltra.lacecode.host.GitAction
import io.github.theaeltra.lacecode.host.GitBlob
import io.github.theaeltra.lacecode.host.GitBranch
import io.github.theaeltra.lacecode.host.GitState
import io.github.theaeltra.lacecode.host.GitSwitch
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostFiles
import io.github.theaeltra.lacecode.host.HostGit
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class ChangeGroup(@StringRes val title: Int) {
    Merge(R.string.merge_changes),
    Staged(R.string.staged_changes),
    Changes(R.string.changes),
}

internal data class Change(
    val path: HostPath,
    /** Where a renamed file was before. */
    val original: HostPath?,
    val letter: Char,
    val group: ChangeGroup,
    val isSubmodule: Boolean = false,
) {
    val isUntracked get() = letter == UNTRACKED
}

/** How the explorer shows a file or folder. [color] is a color id. Folders have no letter. */
internal data class Decoration(val letter: Char?, val color: String)

internal const val UNTRACKED = 'U'
private const val CONFLICT = '!'

/** A file that is staged and was changed again is there twice. */
internal fun changesOf(state: GitState): List<Change> = state.entries.flatMap { entry ->
    when {
        entry.isConflict -> listOf(Change(entry.path, null, CONFLICT, ChangeGroup.Merge, entry.isSubmodule))
        entry.worktree == '?' -> listOf(Change(entry.path, null, UNTRACKED, ChangeGroup.Changes, entry.isSubmodule))
        else -> listOfNotNull(
            Change(entry.path, entry.original, entry.index, ChangeGroup.Staged, entry.isSubmodule)
                .takeIf { entry.index != '.' },
            Change(entry.path, null, entry.worktree, ChangeGroup.Changes, entry.isSubmodule)
                .takeIf { entry.worktree != '.' },
        )
    }
}

internal fun colorOf(letter: Char) = when (letter) {
    CONFLICT -> "gitDecoration.conflictingResourceForeground"
    UNTRACKED -> "gitDecoration.untrackedResourceForeground"
    'A' -> "gitDecoration.addedResourceForeground"
    'D' -> "gitDecoration.deletedResourceForeground"
    'R', 'C' -> "gitDecoration.renamedResourceForeground"
    else -> "gitDecoration.modifiedResourceForeground"
}

/** The newest state of each changed file, and a color for the folders around them. */
internal fun decorationsOf(root: HostPath, changes: List<Change>): Map<HostPath, Decoration> {
    val decorations = HashMap<HostPath, Decoration>()
    // A folder takes the color of what matters most in it.
    val order = listOf(colorOf(CONFLICT), colorOf('M'), colorOf(UNTRACKED))
    for (change in changes.sortedBy { it.group == ChangeGroup.Staged }) {
        if (change.path !in decorations) {
            decorations[change.path] = Decoration(change.letter, colorOf(change.letter))
        }
        val color = colorOf(change.letter).takeIf { it in order } ?: colorOf('M')
        var folder = change.path.parent
        while (folder != null && folder != root && folder.isIn(root)) {
            val current = decorations[folder]
            if (current != null && order.indexOf(current.color) <= order.indexOf(color)) break
            decorations[folder] = Decoration(null, color)
            folder = folder.parent
        }
    }
    return decorations
}

internal class GitFailure(val message: Message, val offer: GitOffer? = null)

internal sealed interface GitOffer {
    /** Joins both sides after they went apart. */
    data object Merge : GitOffer

    data class Terminal(val command: String) : GitOffer
}

/** The repository of a project. Does nothing until the folder is trusted. Only for the main thread. */
internal class SourceControl(
    private val scope: CoroutineScope,
    private val folder: HostPath,
    val git: HostGit,
    private val files: HostFiles,
    private val editors: Editors,
    private val notices: Notices,
    private val isTrusted: () -> Boolean,
    private val onTreeChanged: () -> Unit,
    private val openTerminal: (String) -> Unit,
) {
    /** Null when there is none, or when it is not known yet. */
    var repository by mutableStateOf<GitState?>(null)
        private set
    var isKnown by mutableStateOf(false)
        private set

    /** Why the state could not be read. */
    var problem by mutableStateOf<Message?>(null)
        private set
    val changes by derivedStateOf { repository?.let(::changesOf).orEmpty() }
    val decorations by derivedStateOf {
        repository?.let { decorationsOf(it.root, changes) }.orEmpty()
    }

    var message by mutableStateOf(TextFieldValue())

    /** What runs now, as a string id. */
    var busy by mutableStateOf<Int?>(null)
        private set
    var progress by mutableStateOf<String?>(null)
        private set
    var failure by mutableStateOf<GitFailure?>(null)

    var branches by mutableStateOf<List<GitBranch>?>(null)
        private set
    var isPickingBranch by mutableStateOf(false)

    val hasStaged get() = changes.any { it.group == ChangeGroup.Staged }
    val canCommit
        get() = repository != null && busy == null && message.text.isNotBlank() &&
            changes.none { it.group == ChangeGroup.Merge } &&
            (changes.isNotEmpty() || repository?.operation != null)

    /** Called when other folders have to be watched. */
    var onRepositoryMoved: () -> Unit = {}

    /** The status was read again. */
    var onRefreshed: () -> Unit = {}

    private val turns = Mutex()
    private var working: Job? = null
    private var reading: Job? = null
    private var soon: Job? = null
    private var isStale = false
    private var readMs = 0L

    /** The message that Git prepared and the user did not write. */
    private var prepared: String? = null

    // Reading

    fun refresh() {
        if (!isTrusted()) {
            accept(null)
            isKnown = false
            return
        }
        if (reading?.isActive == true) {
            isStale = true
            return
        }
        reading = scope.launch {
            do {
                isStale = false
                try {
                    read()
                } catch (error: HostException) {
                    // What was known stays until the connection is back.
                    if (error.code != "disconnected") problem = explain(error)
                }
            } while (isStale)
        }
    }

    /** For changes that come in groups. */
    /** The staged version of a file, null when Git does not know it. */
    suspend fun staged(path: HostPath): GitBlob? {
        val root = repository?.root?.takeIf(path::isIn) ?: return null
        return git.content(root, path, fromHead = false)
    }

    private fun refreshSoon() {
        if (soon?.isActive == true) return
        soon = scope.launch {
            delay(maxOf(REST_MS, readMs * 3))
            refresh()
        }
    }

    /** Looks again and again while the view is visible, because not every folder is watched. */
    suspend fun watch() {
        while (true) {
            refresh()
            reading?.join()
            delay(maxOf(LOOK_MS, readMs * 10))
        }
    }

    fun onChanges(changes: Changes) {
        if (changes.rescan || changes.paths.any { !it.name.endsWith(".lock") }) refreshSoon()
    }

    /** Folders in which Git writes when someone uses it in a terminal. */
    fun watched(): List<HostPath> {
        val state = repository ?: return emptyList()
        val gitDir = state.gitDir ?: return emptyList()
        val remote = state.upstream?.substringBefore('/')
        return listOfNotNull(gitDir, remote?.let { gitDir.child("refs").child("remotes").child(it) })
    }

    private suspend fun read(): GitState? {
        val start = System.nanoTime()
        val state = git.status(folder)
        readMs = (System.nanoTime() - start) / 1_000_000
        if (!isTrusted()) return null
        accept(state)
        isKnown = true
        problem = null
        return state
    }

    private fun accept(state: GitState?) {
        val before = repository
        val watched = watched()
        repository = state
        if (watched != watched()) onRepositoryMoved()
        onRefreshed()
        val suggestion = state?.message?.takeIf { state.operation != null }
        if (suggestion != null && before?.operation == null && message.text.isBlank()) {
            prepared = suggestion
            message = TextFieldValue(suggestion, TextRange(suggestion.length))
        } else if (state?.operation == null && prepared != null) {
            if (message.text == prepared) message = TextFieldValue()
            prepared = null
        }
    }

    // Working

    /** One after the other. A failure is shown in the view, or as a notice when [isElsewhere]. */
    fun act(
        @StringRes label: Int,
        terminal: String? = null,
        isPull: Boolean = false,
        changesFiles: Boolean = false,
        isElsewhere: Boolean = false,
        work: suspend () -> Unit,
    ): Job {
        var job: Job? = null
        val started = scope.launch(start = CoroutineStart.LAZY) {
            turns.withLock {
                busy = label
                failure = null
                working = job
                try {
                    work()
                } catch (error: HostException) {
                    val failed = failed(error, terminal, isPull)
                    if (isElsewhere) notices.show(failed.message) else failure = failed
                } finally {
                    busy = null
                    progress = null
                    working = null
                    if (changesFiles) {
                        onTreeChanged()
                        editors.check(null)
                    }
                    refresh()
                }
            }
        }
        job = started
        started.start()
        return started
    }

    fun cancel() {
        working?.cancel()
    }

    private suspend fun failed(error: HostException, terminal: String?, isPull: Boolean): GitFailure {
        val message = explain(error)
        val offer = when {
            error.code == "credentials_needed" -> terminal?.let { GitOffer.Terminal(it) }
            error.code == "git_failed" && isPull && isApart() -> GitOffer.Merge
            else -> null
        }
        return GitFailure(message, offer)
    }

    private suspend fun isApart(): Boolean {
        val state = try {
            read()
        } catch (_: HostException) {
            null
        }
        return state != null && state.ahead > 0 && state.behind > 0 && state.operation == null
    }

    private suspend fun run(action: GitAction) {
        git.run(repository?.root ?: folder, action) { line ->
            scope.launch { if (busy != null) progress = line }
        }
    }

    private suspend fun save(paths: List<HostPath>): Boolean =
        editors.open.filter { file -> file.isDirty && paths.any { file.path.isIn(it) } }.all { editors.save(it) }

    fun initialize() {
        act(R.string.git_working) { run(GitAction.Init) }
    }

    fun stage(changes: List<Change>) {
        val root = repository?.root ?: return
        val paths = pathsOf(changes)
        act(R.string.staging) { if (save(paths)) git.stage(root, paths) }
    }

    fun unstage(changes: List<Change>) {
        val root = repository?.root ?: return
        act(R.string.unstaging) { git.unstage(root, pathsOf(changes)) }
    }

    /** Unsaved text is saved first, so that the copy in the trash has it too. */
    fun discard(changes: List<Change>) {
        val root = repository?.root ?: return
        val paths = changes.map { it.path }
        val untracked = changes.filter { it.isUntracked }.map { it.path }.toSet()
        act(R.string.discarding, changesFiles = true) {
            if (!save(paths)) return@act
            val discarded = editors.whileIdle(paths) {
                git.discard(root, paths).onEach { if (it.path in untracked) editors.onDeleted(it.path) }
            }
            val message = when (discarded.size) {
                0 -> return@act
                1 -> Message(R.string.discarded_one, HostText.display(discarded.single().path.name))
                else -> Message(R.string.discarded_many, discarded.size)
            }
            notices.show(message, NoticeAction(R.string.undo) { bringBack(discarded) })
        }
    }

    private fun bringBack(discarded: List<Discarded>) {
        act(R.string.git_working, changesFiles = true) {
            putBack(files, editors, discarded)
        }
    }

    /** With nothing staged, everything is committed. */
    fun commit(amend: Boolean = false) {
        val text = message.text.trim()
        act(R.string.committing) {
            var state = read() ?: return@act
            val isEverything = !amend && changesOf(state).none { it.group == ChangeGroup.Staged }
            if (isEverything) {
                if (!save(listOf(state.root))) return@act
                state = read() ?: return@act
                if (state.isTruncated) {
                    failure = GitFailure(Message(R.string.too_many_to_commit))
                    return@act
                }
                git.stage(state.root, pathsOf(changesOf(state).filter { it.group == ChangeGroup.Changes }))
            }
            git.commit(state.root, text, amend)
            if (message.text.trim() == text) message = TextFieldValue()
        }
    }

    fun fetch() {
        act(R.string.fetching, terminal = "git fetch") { run(GitAction.Fetch) }
    }

    fun pull() {
        act(R.string.pulling, terminal = "git pull", isPull = true, changesFiles = true) { run(GitAction.Pull) }
    }

    fun pullAndMerge() {
        act(R.string.pulling, terminal = "git pull --no-rebase", changesFiles = true) { run(GitAction.PullMerge) }
    }

    fun push() {
        if (repository?.upstream == null) return publish()
        act(R.string.pushing, terminal = "git push") { run(GitAction.Push) }
    }

    private fun publish() {
        act(R.string.pushing, terminal = "git push -u origin HEAD") {
            try {
                run(GitAction.Publish)
            } catch (error: HostException) {
                if (error.code != "not_found") throw error
                failure = GitFailure(Message(R.string.git_no_remote))
            }
        }
    }

    /** Pulls, then pushes when there is something to push. */
    fun sync() {
        if (repository?.upstream == null) return publish()
        act(R.string.syncing, terminal = "git pull && git push", isPull = true, changesFiles = true) {
            run(GitAction.Pull)
            if ((read()?.ahead ?: 0) > 0) run(GitAction.Push)
        }
    }

    fun abort() {
        act(R.string.git_working, changesFiles = true) { run(GitAction.Abort) }
    }

    fun proceed() {
        act(R.string.git_working, changesFiles = true) { run(GitAction.Continue) }
    }

    fun accept(offer: GitOffer) {
        failure = null
        when (offer) {
            GitOffer.Merge -> pullAndMerge()
            is GitOffer.Terminal -> openTerminal(offer.command)
        }
    }

    // Branches

    fun pickBranch() {
        val root = repository?.root ?: return
        branches = null
        isPickingBranch = true
        scope.launch {
            try {
                branches = git.branches(root)
            } catch (error: HostException) {
                isPickingBranch = false
                notices.show(explain(error))
            }
        }
    }

    fun switchTo(branch: GitBranch) {
        val local = branch.name.substringAfter('/')
        when {
            branch.isCurrent -> isPickingBranch = false
            !branch.isRemote -> switchTo(branch.name, GitSwitch.Switch)
            branches.orEmpty().any { !it.isRemote && it.name == local } -> switchTo(local, GitSwitch.Switch)
            else -> switchTo(branch.name, GitSwitch.Track)
        }
    }

    fun createBranch(name: String) = switchTo(name, GitSwitch.Create)

    private fun switchTo(name: String, how: GitSwitch) {
        isPickingBranch = false
        val root = repository?.root ?: return
        act(R.string.switching_branch, changesFiles = true) { git.switchTo(root, name, how) }
    }

    companion object {
        const val REST_MS = 500L
        const val LOOK_MS = 5_000L

        fun explain(error: HostException) = when (error.code) {
            "credentials_needed" -> Message(R.string.git_needs_sign_in)
            "git_failed" -> Message(R.string.git_says, error.message.orEmpty())
            "tool_missing" -> Message(R.string.git_missing)
            "unsupported" -> Message(R.string.git_unsupported)
            else -> Message.reason(error)
        }

        fun pathsOf(changes: List<Change>) = changes.flatMap { listOfNotNull(it.path, it.original) }.distinct()
    }
}

/** The folder name that Git would give a copy of the repository at [address]. Null when it has none. */
internal fun repositoryName(address: String): String? = address
    .trim()
    .trimEnd('/')
    .removeSuffix("/.git")
    .trimEnd('/')
    .substringAfterLast('/')
    .substringAfterLast(':')
    .removeSuffix(".git")
    .takeIf { it.isNotBlank() && it != "." && it != ".." }

/** Undoes discarding or reverting. What took the place of the files meanwhile goes to the trash. */
internal suspend fun putBack(files: HostFiles, editors: Editors, discarded: List<Discarded>) {
    editors.whileIdle(discarded.map { it.path }) {
        for (item in discarded) {
            try {
                files.trash(item.path)
            } catch (error: HostException) {
                if (error.code != "not_found") throw error
            }
            if (item.id != null) files.restore(item.id)
        }
    }
}
