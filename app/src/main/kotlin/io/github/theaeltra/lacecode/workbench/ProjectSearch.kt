package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.editor.SearchQuery
import io.github.theaeltra.lacecode.editor.TextMatch
import io.github.theaeltra.lacecode.host.FileMatches
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.host.HostTextSearch
import io.github.theaeltra.lacecode.host.TextSearch
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface SearchRow {
    val key: String

    data class File(val file: FileMatches, val isCollapsed: Boolean) : SearchRow {
        override val key = file.path.text
    }

    data class Match(val file: FileMatches, val match: TextMatch) : SearchRow {
        // No path contains a zero character.
        override val key = "${file.path.text}\u0000${match.number}"
    }
}

/** The text of [match] fitted for a narrow list, and where the match is in it. */
internal fun narrowed(match: TextMatch): Pair<String, IntRange> {
    val end = match.end.coerceIn(0, match.text.length)
    val start = match.start.coerceIn(0, end)
    if (start <= BEFORE_MATCH) return match.text to (start until end)
    var cut = start - BEFORE_MATCH / 2
    if (match.text[cut].isLowSurrogate()) cut++
    return "…" + match.text.substring(cut) to (start - cut + 1 until end - cut + 1)
}

private const val BEFORE_MATCH = 24

/** Finds and replaces text in all files of a project. Only for the main thread. */
internal class ProjectSearch(
    private val scope: CoroutineScope,
    private val root: HostPath,
    private val search: HostTextSearch,
    private val editors: Editors,
    private val notices: Notices,
) {
    class TextChange(val file: OpenFile, val version: Long)

    /** What the last replacement did. */
    class Done(val matches: Int, val files: Int, val undo: Undo)

    class Undo(val id: String?, val paths: List<HostPath>, val texts: List<TextChange>)

    private data class MatchKey(val path: HostPath, val line: Int, val start: Int, val text: String)

    var text by mutableStateOf(TextFieldValue())
        private set
    var replacement by mutableStateOf(TextFieldValue())
        private set
    var include by mutableStateOf(TextFieldValue())
        private set
    var exclude by mutableStateOf(TextFieldValue())
        private set
    var query by mutableStateOf(SearchQuery(""))
        private set
    var isReplacing by mutableStateOf(false)
        private set
    var showsFilters by mutableStateOf(false)

    /** The field should get the focus. The field resets this. */
    var wantsFocus by mutableStateOf(false)

    var results by mutableStateOf(emptyList<FileMatches>())
        private set
    var isRunning by mutableStateOf(false)
        private set
    var isTruncated by mutableStateOf(false)
        private set
    var problem by mutableStateOf<Message?>(null)
        private set
    var done by mutableStateOf<Done?>(null)
        private set
    private var isChanging by mutableStateOf(false)
    private var collapsed by mutableStateOf(emptySet<HostPath>())

    val matchCount by derivedStateOf { results.sumOf { it.matches.size } }
    val rows by derivedStateOf {
        buildList {
            for (file in results) {
                val isCollapsed = file.path in collapsed
                add(SearchRow.File(file, isCollapsed))
                if (!isCollapsed) file.matches.forEach { add(SearchRow.Match(file, it)) }
            }
        }
    }

    /** The results have to be those of the current query, or the preview would lie. */
    val canReplace get() = isReplacing && !isRunning && !isChanging && results.isNotEmpty()

    private var job: Job? = null
    private var dismissedFiles = emptySet<HostPath>()
    private var dismissedMatches = emptySet<MatchKey>()

    /** [selected] is looked for at once when it is not empty. */
    fun open(selected: String, isReplacing: Boolean) {
        if (isReplacing) showReplacement(true)
        if (selected.isNotEmpty()) change(query.copy(text = if (query.isRegex) escapeRegex(selected) else selected), 0)
        text = TextFieldValue(query.text, TextRange(0, query.text.length))
        wantsFocus = true
    }

    fun onTyped(value: TextFieldValue) {
        text = value
        if (value.text != query.text) change(query.copy(text = value.text), PAUSE_MS)
    }

    fun change(query: SearchQuery, wait: Long = 0) {
        this.query = query
        startOver(wait)
    }

    fun onReplacement(value: TextFieldValue) {
        val isSame = value.text == replacement.text
        replacement = value
        if (!isSame) restart(PAUSE_MS)
    }

    fun onInclude(value: TextFieldValue) {
        val isSame = value.text == include.text
        include = value
        if (!isSame) startOver(PAUSE_MS)
    }

    fun onExclude(value: TextFieldValue) {
        val isSame = value.text == exclude.text
        exclude = value
        if (!isSame) startOver(PAUSE_MS)
    }

    fun showReplacement(isShown: Boolean) {
        if (isReplacing == isShown) return
        isReplacing = isShown
        restart(0)
    }

    fun refresh() = startOver(0)

    fun toggle(path: HostPath) {
        collapsed = if (path in collapsed) collapsed - path else collapsed + path
    }

    fun dismiss(file: FileMatches) {
        dismissedFiles = dismissedFiles + file.path
        results = results.filter { it.path != file.path }
    }

    fun dismiss(file: FileMatches, match: TextMatch) {
        dismissedMatches = dismissedMatches + key(file, match)
        results = results.mapNotNull { withoutDismissed(it, dismissedFiles, dismissedMatches) }
    }

    private fun key(file: FileMatches, match: TextMatch) = MatchKey(file.path, match.line, match.start, match.text)

    private fun withoutDismissed(file: FileMatches, files: Set<HostPath>, matches: Set<MatchKey>): FileMatches? {
        if (file.path in files) return null
        if (matches.isEmpty()) return file
        val rest = file.matches.filter { key(file, it) !in matches }
        return if (rest.isEmpty()) null else file.copy(matches = rest)
    }

    // Searching

    private fun startOver(wait: Long) {
        dismissedFiles = emptySet()
        dismissedMatches = emptySet()
        collapsed = emptySet()
        done = null
        restart(wait)
    }

    /** The old results stay until there are new ones. */
    private fun restart(wait: Long) {
        job?.cancel()
        if (query.text.isEmpty()) {
            isRunning = false
            isTruncated = false
            problem = null
            results = emptyList()
            return
        }
        isRunning = true
        job = scope.launch {
            delay(wait)
            run()
            isRunning = false
        }
    }

    private suspend fun run() {
        val wanted = TextSearch(query, include.text, exclude.text, replacement.text.takeIf { isReplacing })
        val unsaved = editors.open.filter { it.isDirty && it.text != null && it.path.isIn(root) }.associateBy { it.path }
        val found = ConcurrentLinkedQueue<FileMatches>()
        try {
            val end = coroutineScope {
                val updates = launch {
                    var shown = 0
                    while (true) {
                        delay(UPDATE_MS)
                        val all = found.toList()
                        if (all.size > shown) results = sorted(all)
                        shown = all.size
                    }
                }
                try {
                    search.search(root, wanted, unsaved.keys.toList()) { found.add(it) }
                } finally {
                    updates.cancel()
                }
            }
            for (path in end.skipped) {
                val listed = unsaved[path]?.text?.list(wanted.query, wanted.replacement.orEmpty()) ?: continue
                if (listed.matches.isEmpty()) continue
                val matches = if (isReplacing) listed.matches else listed.matches.map { it.copy(replacement = null) }
                found.add(FileMatches(path, version = null, matches, listed.version))
            }
            results = sorted(found.toList())
            isTruncated = end.isTruncated
            problem = null
        } catch (error: HostException) {
            results = emptyList()
            isTruncated = false
            problem = if (error.code == "bad_pattern") {
                Message(R.string.wrong_regex, error.message.orEmpty())
            } else {
                Message.reason(error)
            }
        }
    }

    private suspend fun sorted(found: List<FileMatches>): List<FileMatches> {
        val files = dismissedFiles
        val matches = dismissedMatches
        return withContext(Dispatchers.Default) {
            found.mapNotNull { withoutDismissed(it, files, matches) }.sortedBy { it.path.text }
        }
    }

    // Replacing

    fun replaceAll() = replace(results)

    fun replace(file: FileMatches) = replace(listOf(file))

    fun replace(file: FileMatches, match: TextMatch) = replace(listOf(file.copy(matches = listOf(match))))

    private fun replace(wanted: List<FileMatches>) {
        if (!canReplace) return
        isChanging = true
        scope.launch {
            try {
                replaceNow(wanted, query, replacement.text)
            } finally {
                isChanging = false
            }
        }
    }

    private suspend fun replaceNow(wanted: List<FileMatches>, query: SearchQuery, template: String) {
        // Text that became unsaved since the search is not what was found.
        val (changed, usable) = wanted.partition { item ->
            item.version != null && editors.open.any { it.path == item.path && it.isDirty }
        }
        val failed = changed.associate { it.path to "conflict" }.toMutableMap()
        val (onDisk, unsaved) = usable.partition { it.version != null }
        val texts = mutableListOf<TextChange>()
        for (item in unsaved) {
            val file = editors.open.find { it.path == item.path }
            val text = file?.text
            if (text != null && text.replace(query, template, item.textVersion, item.matches.map { it.number })) {
                editors.onReplaced(file)
                texts += TextChange(file, text.version)
            } else {
                failed[item.path] = "conflict"
            }
        }
        var id: String? = null
        if (onDisk.isNotEmpty()) {
            val paths = onDisk.map { it.path }
            try {
                val replaced = editors.whileIdle(paths) { search.replace(root, query, template, onDisk) }
                id = replaced.id
                failed += replaced.failed
            } catch (error: HostException) {
                paths.forEach { failed[it] = error.code }
                notices.show(Message(R.string.replace_stopped, Message.reason(error)))
            }
            editors.check(paths)
        }
        val replaced = wanted.filter { it.path !in failed }
        val paths = onDisk.map { it.path }.filter { it !in failed }
        if (replaced.isNotEmpty()) {
            done = Done(replaced.sumOf { it.matches.size }, replaced.size, Undo(id, paths, texts))
        }
        remove(replaced)
        tellFailed(failed)
    }

    /** What is left in a changed file has moved, so it is searched again. */
    private fun remove(replaced: List<FileMatches>) {
        val gone = replaced.associate { file -> file.path to file.matches.map { it.number }.toSet() }
        results = results.mapNotNull { file ->
            val numbers = gone[file.path] ?: return@mapNotNull file
            val rest = file.matches.filter { it.number !in numbers }
            if (rest.isEmpty()) null else file.copy(matches = rest)
        }
        if (isTruncated || results.any { it.path in gone }) restart(0)
    }

    private fun tellFailed(failed: Map<HostPath, String>) {
        val changed = failed.values.count { it == "conflict" }
        val other = failed.entries.firstOrNull { it.value != "conflict" && it.value != "disconnected" }
        if (other != null) {
            val name = HostText.display(other.key.name)
            val reason = Message.reason(HostException(other.value, ""))
            notices.show(Message(R.string.could_not_replace, name, reason))
        } else if (changed > 0) {
            notices.show(Message(R.string.changed_since_search, changed), NoticeAction(R.string.search_again, ::refresh))
        }
    }

    fun undo() {
        val undone = done ?: return
        if (isChanging) return
        done = null
        isChanging = true
        scope.launch {
            try {
                undoNow(undone)
            } finally {
                isChanging = false
            }
        }
    }

    private suspend fun undoNow(undone: Done) {
        val undo = undone.undo
        var left = 0
        for (change in undo.texts) {
            val text = change.file.text
            if (text != null && text.version == change.version) {
                text.undo()
                editors.onReplaced(change.file)
            } else {
                left++
            }
        }
        if (undo.id != null) {
            try {
                left += editors.whileIdle(undo.paths) { search.undo(root, undo.id) }.failed.size
            } catch (error: HostException) {
                // The host still has the old content.
                done = Done(undone.matches, undone.files, Undo(undo.id, undo.paths, emptyList()))
                notices.show(Message(R.string.could_not_undo, Message.reason(error)))
            }
            editors.check(undo.paths)
        }
        if (left > 0) notices.show(Message(R.string.not_undone, left))
        restart(0)
    }

    private companion object {
        const val PAUSE_MS = 300L
        const val UPDATE_MS = 100L
    }
}
