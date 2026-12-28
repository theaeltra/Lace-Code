package io.github.theaeltra.lacecode.workbench

import androidx.annotation.StringRes
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.Changes
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostFiles
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.host.OnConflict
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Paths that wait for Paste. */
internal class Clip(val paths: List<HostPath>, val isCut: Boolean)

/** What to do with something that has the same name. */
internal enum class ConflictChoice(val onConflict: OnConflict?) {
    Replace(OnConflict.Replace),
    KeepBoth(OnConflict.KeepBoth),
    Skip(null),
    Stop(null),
}

internal class ConflictAnswer(val choice: ConflictChoice, val forAll: Boolean = false)

/** [isSeveral] says that more items follow, which the answer can cover too. */
internal class ConflictQuestion(val name: String, val isSeveral: Boolean = false) {
    val answer = CompletableDeferred<ConflictAnswer>()
}

/** The tree of a project and everything that changes files in it. Only for the main thread. */
internal class Explorer(
    private val scope: CoroutineScope,
    private val files: HostFiles,
    val root: HostPath,
    private val editors: Editors,
    private val notices: Notices,
) {
    var contents by mutableStateOf<Map<HostPath, Contents>>(emptyMap())
        private set
    var expanded by mutableStateOf<Set<HostPath>>(emptySet())
        private set
    var selected by mutableStateOf<HostPath?>(null)

    /** The chosen items while several are being selected, else null. */
    var marked by mutableStateOf<Set<HostPath>?>(null)
        private set
    var input by mutableStateOf<NameInput?>(null)
        private set
    var clip by mutableStateOf<Clip?>(null)
        private set
    var question by mutableStateOf<ConflictQuestion?>(null)
        private set

    val rows by derivedStateOf { flatten(root, contents, expanded, input) }

    /** Counts requests per folder, so that a late answer does not replace a newer one. */
    private val turns = mutableMapOf<HostPath, Int>()
    private var watched = emptySet<HostPath>()
    private var watching: Job? = null

    // Reading

    fun restore(folders: Set<HostPath>) {
        expanded = folders.filter { it.isIn(root) && it != root }.toSet()
        refresh()
    }

    fun load(folder: HostPath) {
        val turn = turns.getOrDefault(folder, 0) + 1
        turns[folder] = turn
        if (folder !in contents) contents = contents + (folder to Contents.Loading)
        scope.launch {
            val result = try {
                files.list(folder).let { Contents.Loaded(it.entries, it.truncated) }
            } catch (error: HostException) {
                // The reload after the next connection brings news.
                if (error.code == "disconnected" && contents[folder] is Contents.Loaded) return@launch
                if (error.code == "not_found" && folder != root) null else Contents.Failed(Message.reason(error))
            }
            if (turns[folder] != turn) return@launch
            if (result == null) {
                forget(folder)
            } else {
                contents = contents + (folder to result)
                if (result is Contents.Loaded && !result.truncated) {
                    val names = result.entries.map { it.name }.toSet()
                    unmark { it.parent == folder && it.name !in names }
                }
            }
        }
    }

    private fun forget(folder: HostPath) {
        contents = contents.filterKeys { !it.isIn(folder) }
        expanded = expanded.filter { !it.isIn(folder) }.toSet()
        unmark { it.isIn(folder) }
        follow()
    }

    fun refresh() {
        load(root)
        expanded.forEach(::load)
    }

    fun toggle(folder: HostPath) {
        if (folder in expanded) {
            expanded = expanded - folder
            follow()
        } else {
            expand(folder)
        }
        editors.saveSession()
    }

    fun expand(folder: HostPath) {
        if (folder == root || !folder.isIn(root) || folder in expanded) return
        expanded = expanded + folder
        load(folder)
        follow()
    }

    fun collapseAll() {
        expanded = emptySet()
        follow()
        editors.saveSession()
    }

    /** Opens the folders above [path] and selects it. */
    fun reveal(path: HostPath) {
        if (!path.isIn(root) || path == root) return
        generateSequence(path.parent) { it.parent }.takeWhile { it != root }.forEach(::expand)
        selected = path
    }

    // Changes from outside

    /** Folders outside the tree that somebody else wants to have watched. */
    var alsoWatched: () -> List<HostPath> = { emptyList() }

    /** Watches what is visible: the open folders and those of the open files. */
    fun follow() {
        watching?.cancel()
        watching = scope.launch {
            delay(WATCH_DELAY_MS)
            val wanted = expanded + root + editors.open.mapNotNull { it.path.parent } + alsoWatched()
            if (wanted == watched) return@launch
            try {
                files.watch(wanted.toList())
            } catch (_: HostException) {
                return@launch
            }
            val added = wanted - watched
            watched = wanted
            // Something may have changed before the watch began.
            added.filter { it in contents }.forEach(::load)
            editors.check(editors.open.map { it.path }.filter { it.parent in added })
        }
    }

    fun changed(changes: Changes) {
        if (changes.rescan) {
            refresh()
            editors.check(null)
            return
        }
        val folders = changes.paths.flatMap { listOfNotNull(it, it.parent) }.toSet()
        folders.filter { it in contents }.forEach(::load)
        editors.check(changes.paths)
    }

    fun onConnected() {
        watched = emptySet()
        follow()
        refresh()
    }

    // Names

    fun startNew(kind: NameKind, folder: HostPath) {
        expand(folder)
        input = NameInput(kind, folder, isFolder = kind == NameKind.NewFolder)
    }

    fun startRename(path: HostPath, isFolder: Boolean) {
        input = NameInput(NameKind.Rename, path.parent ?: return, path.name, isFolder)
    }

    fun cancelInput() {
        input = null
    }

    fun submitInput() {
        val input = input ?: return
        if (input.isBusy) return
        val name = input.text.text
        val isRename = input.kind == NameKind.Rename
        if (isRename && name == HostText.display(input.original)) return cancelInput()
        val siblings = (contents[input.parent] as? Contents.Loaded)?.entries.orEmpty().map { it.name }
        val problem = checkName(name, siblings, isRename)
        if (problem != null) {
            input.error = Message(problem)
            return
        }
        input.isBusy = true
        scope.launch {
            try {
                val path = input.parent.child(name)
                if (isRename) rename(input.parent.child(input.original), path) else create(path, input.kind)
                if (this@Explorer.input === input) cancelInput()
            } catch (error: HostException) {
                input.error = Message.reason(error)
            } finally {
                input.isBusy = false
            }
        }
    }

    private suspend fun create(path: HostPath, kind: NameKind) {
        if (kind == NameKind.NewFolder) files.createFolder(path) else files.create(path)
        load(path.parent ?: root)
        path.parent?.let(::reload)
        reveal(path)
        if (kind == NameKind.NewFile) editors.open(path, keep = true)
    }

    private suspend fun rename(from: HostPath, to: HostPath) {
        editors.whileIdle(listOf(from)) {
            val moved = files.rename(from, to)
            onMoved(from, moved.path)
        }
        load(to.parent ?: root)
    }

    /** New folders on the way change every folder above. */
    private fun reload(folder: HostPath) {
        generateSequence(folder) { it.parent }.takeWhile { it.isIn(root) }.filter { it in contents }.forEach(::load)
    }

    // Selecting several items

    fun startMarking(path: HostPath) {
        input = null
        marked = setOf(path)
    }

    fun toggleMark(path: HostPath) {
        val marked = marked ?: return
        this.marked = (if (path in marked) marked - path else marked + path).ifEmpty { null }
    }

    fun stopMarking() {
        marked = null
    }

    private fun unmark(isGone: (HostPath) -> Boolean) {
        marked = marked?.filterNot(isGone)?.toSet()?.ifEmpty { null }
    }

    /** What an action applies to: the marked items, or else the selected one. */
    fun targets(): List<HostPath> = topmost(marked ?: setOfNotNull(selectedItem()?.path))

    // Moving, copying, deleting

    fun cut(paths: List<HostPath>) {
        clip = Clip(paths, isCut = true)
    }

    fun copy(paths: List<HostPath>) {
        clip = Clip(paths, isCut = false)
        if (marked != null) notices.show(Message(R.string.ready_to_paste))
        stopMarking()
    }

    fun paste(folder: HostPath) {
        val clip = clip ?: return
        if (clip.isCut) this.clip = null
        transfer(clip.paths, folder, isCopy = !clip.isCut)
    }

    fun duplicate(path: HostPath) {
        val folder = path.parent ?: return
        transfer(listOf(path), folder, isCopy = true)
    }

    fun selectedItem(): TreeRow.Item? =
        rows.firstOrNull { it is TreeRow.Item && it.path == selected } as? TreeRow.Item

    /** Where a new item goes: the selected folder, or the folder of the selected file. */
    fun targetFolder(): HostPath {
        val item = selectedItem()
        return when {
            item == null -> root
            item.isFolder -> item.path
            else -> item.path.parent ?: root
        }
    }

    private class Done(val from: HostPath, val to: HostPath, val replaced: String?)

    private enum class Kind(@StringRes val failed: Int, @StringRes val one: Int, @StringRes val many: Int) {
        Copy(R.string.could_not_copy, R.string.copied_one, R.string.copied_many),
        Move(R.string.could_not_move, R.string.moved_one, R.string.moved_many),
        Import(R.string.could_not_import, R.string.imported_one, R.string.imported_many),
    }

    fun transfer(paths: List<HostPath>, folder: HostPath, isCopy: Boolean) {
        stopMarking()
        scope.launch { transfer(paths, folder, if (isCopy) Kind.Copy else Kind.Move, null) }
    }

    /** Moves [items] from outside the project into [folder]. [problem] is what went wrong before. */
    suspend fun adopt(items: List<HostPath>, folder: HostPath, problem: Message?) =
        transfer(items, folder, Kind.Import, problem)

    private suspend fun transfer(paths: List<HostPath>, folder: HostPath, kind: Kind, before: Message?) {
        val done = mutableListOf<Done>()
        var problem = before
        var always: ConflictChoice? = null
        for ((index, path) in paths.withIndex()) {
            if (path.parent == folder && kind == Kind.Move) continue
            val to = folder.child(path.name)
            try {
                try {
                    done += send(path, to, kind, if (path == to) OnConflict.KeepBoth else OnConflict.Fail)
                } catch (error: HostException) {
                    if (error.code != "exists") throw error
                    val choice = always ?: ask(to.name, isSeveral = index < paths.lastIndex).let {
                        if (it.forAll) always = it.choice
                        it.choice
                    }
                    if (choice == ConflictChoice.Stop) break
                    done += send(path, to, kind, choice.onConflict ?: continue)
                }
            } catch (error: HostException) {
                problem = Message(kind.failed, HostText.display(path.name), Message.reason(error))
                break
            }
        }
        if (done.isEmpty()) {
            problem?.let { notices.show(it) }
            return
        }
        expand(folder)
        (paths.mapNotNull { it.parent } + folder).toSet().filter { it in contents }.forEach(::load)
        reveal(done.last().to)
        val message = when {
            done.size > 1 -> Message(kind.many, done.size)
            else -> Message(kind.one, HostText.display(done.first().from.name))
        }
        // After a failure halfway, Undo takes back what came before it.
        notices.show(problem ?: message, NoticeAction(R.string.undo) { undo(done, isNew = kind != Kind.Move) })
    }

    private suspend fun send(from: HostPath, to: HostPath, kind: Kind, onConflict: OnConflict): Done {
        if (kind == Kind.Move) {
            return editors.whileIdle(listOf(from, to)) {
                val moved = files.rename(from, to, onConflict)
                onMoved(from, moved.path)
                Done(from, moved.path, moved.replaced)
            }
        }
        val moved = editors.whileIdle(listOf(to)) {
            if (kind == Kind.Copy) files.copy(from, to, onConflict) else files.rename(from, to, onConflict)
        }
        if (moved.replaced != null) editors.check(listOf(moved.path))
        return Done(from, moved.path, moved.replaced)
    }

    private suspend fun ask(name: String, isSeveral: Boolean): ConflictAnswer {
        val question = ConflictQuestion(HostText.display(name), isSeveral)
        this.question = question
        try {
            return question.answer.await()
        } finally {
            if (this.question === question) this.question = null
        }
    }

    /** [isNew] items had no other place before. */
    private fun undo(done: List<Done>, isNew: Boolean) = attempt {
        for (item in done.asReversed()) {
            if (isNew) {
                editors.whileIdle(listOf(item.to)) {
                    files.trash(item.to)
                    editors.onDeleted(item.to)
                }
            } else {
                editors.whileIdle(listOf(item.to)) {
                    files.rename(item.to, item.from)
                    onMoved(item.to, item.from)
                }
            }
            item.replaced?.let { files.restore(it) }
        }
    }

    fun isFolder(path: HostPath): Boolean {
        val siblings = path.parent?.let { contents[it] } as? Contents.Loaded
        return path == root || siblings?.entries.orEmpty().any { it.name == path.name && it.isFolder }
    }

    fun delete(paths: List<HostPath>) {
        stopMarking()
        scope.launch {
            val ids = mutableListOf<String>()
            var problem: Message? = null
            for (path in paths) {
                try {
                    editors.whileIdle(listOf(path)) {
                        ids += files.trash(path)
                        editors.onDeleted(path)
                    }
                    forget(path)
                } catch (error: HostException) {
                    problem = Message(R.string.could_not_delete, HostText.display(path.name), Message.reason(error))
                    break
                }
            }
            paths.mapNotNull { it.parent }.toSet().filter { it in contents }.forEach(::load)
            if (ids.isEmpty()) {
                problem?.let { notices.show(it) }
                return@launch
            }
            val message = when (paths.size) {
                1 -> Message(R.string.deleted_one, HostText.display(paths.first().name))
                else -> Message(R.string.deleted_many, paths.size)
            }
            val action = NoticeAction(R.string.undo) { attempt { ids.forEach { files.restore(it) } } }
            notices.show(problem ?: message, action)
        }
    }

    private fun attempt(action: suspend () -> Unit) {
        scope.launch {
            try {
                action()
            } catch (error: HostException) {
                notices.show(Message(R.string.could_not_undo, Message.reason(error)))
            }
            refresh()
            editors.check(null)
        }
    }

    /** Keeps the tree as it was, under the new name. */
    private fun onMoved(from: HostPath, to: HostPath) {
        expanded = expanded.map { it.moved(from, to) }.toSet()
        contents = contents.mapKeys { it.key.moved(from, to) }
        selected = selected?.moved(from, to)
        marked = marked?.map { it.moved(from, to) }?.toSet()
        editors.onMoved(from, to)
    }

    private companion object {
        const val WATCH_DELAY_MS = 50L
    }
}
