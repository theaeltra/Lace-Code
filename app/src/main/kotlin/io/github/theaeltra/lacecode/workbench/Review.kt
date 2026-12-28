package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.editor.DiffChange
import io.github.theaeltra.lacecode.editor.TextDiff
import io.github.theaeltra.lacecode.editor.compareTexts
import io.github.theaeltra.lacecode.editor.diffRows
import io.github.theaeltra.lacecode.host.FileVersion
import io.github.theaeltra.lacecode.host.HostException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Compares the version of a file on disk with its open text. Only for the main thread. */
internal class Review(
    private val scope: CoroutineScope,
    val file: OpenFile,
    private val editors: Editors,
    private val compare: suspend (ByteArray, ByteArray, String) -> TextDiff? = ::compareTexts,
) {
    /** The old side is the disk. Null until it is loaded. */
    var diff by mutableStateOf<TextDiff?>(null)
        private set
    var problem by mutableStateOf<Message?>(null)
        private set

    /** The lines are equal, but not the bytes: line endings or a byte order mark. */
    var hasHiddenDifference by mutableStateOf(false)
        private set
    private var opened by mutableStateOf(emptySet<Int>())
    val rows by derivedStateOf { diff?.let { diffRows(it, opened) }.orEmpty() }

    private var taken by mutableIntStateOf(0)
    val canUndo get() = taken > 0

    private var disk = ByteArray(0)
    private var seen: FileVersion? = null

    /** The version of the text that [diff] shows. */
    private var version = -1L

    /** The version of the text after the last change made here. */
    private var ownVersion = -1L
    private var loading: Job? = null

    /** Compares again. What is shown stays until the result is there. */
    fun load() {
        loading?.cancel()
        loading = scope.launch {
            try {
                compareNow()
            } catch (error: HostException) {
                fail(if (error.code == "too_large") Message(R.string.too_large_to_compare) else Message.reason(error))
            }
        }
    }

    private suspend fun compareNow() {
        val content = editors.readDisk(file, MAX_SIZE)
        val text = file.text ?: return
        // A change during the copy only makes [take] refuse later.
        val version = text.version
        val mine = text.snapshot()?.bytes ?: return
        if (mine.size > MAX_SIZE) return fail(Message(R.string.too_large_to_compare))
        val isText = !Editors.isBinary(content.bytes)
        val diff = (if (isText) compare(content.bytes, mine, file.path.name) else null)
            ?: return fail(Message(R.string.disk_is_not_text))
        disk = content.bytes
        seen = content.version
        this.version = version
        opened = emptySet()
        hasHiddenDifference = diff.changes.isEmpty() && !content.bytes.contentEquals(mine)
        problem = null
        this.diff = diff
    }

    private fun fail(message: Message) {
        diff = null
        problem = message
    }

    fun open(gap: Int) {
        opened = opened + gap
    }

    /** Puts the lines from the disk into the text. */
    fun take(change: DiffChange) {
        val text = file.text ?: return
        val isTaken =
            text.takeLines(version, change.newStart, change.newEnd, disk, change.oldStart, change.oldEnd)
        if (isTaken) {
            if (ownVersion != version) taken = 0
            taken++
            ownVersion = text.version
            editors.onReplaced(file)
        }
        load()
    }

    /** Takes back the last [take], unless the text was changed elsewhere since. */
    fun undo() {
        val text = file.text ?: return
        if (taken > 0 && text.version == ownVersion) {
            text.undo()
            taken--
            ownVersion = text.version
            editors.onReplaced(file)
        } else {
            taken = 0
        }
        load()
    }

    fun useDisk() = editors.useDisk(file)

    /** Saves the text over exactly the version that is shown here. */
    fun keepMine() = editors.keepMine(file, seen)

    fun stop() {
        loading?.cancel()
    }

    companion object {
        const val MAX_SIZE = 2L * 1024 * 1024
    }
}
