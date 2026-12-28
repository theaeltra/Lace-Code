package io.github.theaeltra.lacecode.workbench

import androidx.annotation.StringRes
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
import io.github.theaeltra.lacecode.host.HostPath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal typealias Compare = suspend (ByteArray, ByteArray, String) -> TextDiff?

internal class ReviewAction(
    @StringRes val label: Int,
    val isMain: Boolean = false,
    /** Whether the review is over after it. */
    val closes: Boolean = false,
    val run: () -> Unit,
)

/** Two versions of a file. Only for the main thread. */
internal abstract class Review(protected val scope: CoroutineScope, private val compare: Compare) {
    abstract val path: HostPath

    @get:StringRes
    abstract val oldSide: Int

    @get:StringRes
    abstract val newSide: Int

    /** Null until it is loaded. */
    var diff by mutableStateOf<TextDiff?>(null)
        private set
    var problem by mutableStateOf<Message?>(null)
        private set

    /** The lines are equal, but not the bytes: line endings or a byte order mark. */
    var hasHiddenDifference by mutableStateOf(false)
        private set
    private var opened by mutableStateOf(emptySet<Int>())
    val rows by derivedStateOf { diff?.let { diffRows(it, opened) }.orEmpty() }

    open val canUndo get() = false

    private var oldBytes = ByteArray(0)
    private var newBytes = ByteArray(0)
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

    protected abstract suspend fun compareNow()

    /** Whether the two versions are shown now. */
    protected suspend fun show(old: ByteArray, new: ByteArray, @StringRes notText: Int): Boolean {
        val isShown = diff != null && oldBytes.contentEquals(old) && newBytes.contentEquals(new)
        if (isShown) return true
        if (old.size > MAX_SIZE || new.size > MAX_SIZE) {
            fail(Message(R.string.too_large_to_compare))
            return false
        }
        val isText = !Editors.isBinary(old) && !Editors.isBinary(new)
        val diff = if (isText) compare(old, new, path.name) else null
        if (diff == null) {
            fail(Message(notText))
            return false
        }
        oldBytes = old
        newBytes = new
        opened = emptySet()
        hasHiddenDifference = diff.changes.isEmpty() && !old.contentEquals(new)
        problem = null
        this.diff = diff
        return true
    }

    protected fun fail(message: Message) {
        diff = null
        problem = message
    }

    fun open(gap: Int) {
        opened = opened + gap
    }

    abstract fun actions(change: DiffChange): List<ReviewAction>

    abstract val fileActions: List<ReviewAction>

    open fun undo() {}

    fun stop() {
        loading?.cancel()
    }

    companion object {
        const val MAX_SIZE = 2L * 1024 * 1024
    }
}

/** Compares the version of a file on disk with its open text. */
internal class DiskReview(
    scope: CoroutineScope,
    val file: OpenFile,
    private val editors: Editors,
    compare: Compare = ::compareTexts,
) : Review(scope, compare) {
    override val path get() = file.path
    override val oldSide = R.string.side_disk
    override val newSide = R.string.side_mine

    private var taken by mutableIntStateOf(0)
    override val canUndo get() = taken > 0

    private var disk = ByteArray(0)
    private var seen: FileVersion? = null

    /** The version of the text that [diff] shows. */
    private var version = -1L

    /** The version of the text after the last change made here. */
    private var ownVersion = -1L

    override suspend fun compareNow() {
        val content = editors.readDisk(file, MAX_SIZE)
        val text = file.text ?: return
        // A change during the copy only makes [take] refuse later.
        val version = text.version
        val mine = text.snapshot()?.bytes ?: return
        if (!show(content.bytes, mine, notText = R.string.disk_is_not_text)) return
        disk = content.bytes
        seen = content.version
        this.version = version
    }

    override fun actions(change: DiffChange) = listOf(ReviewAction(R.string.take_from_disk) { take(change) })

    override val fileActions
        get() = listOf(
            ReviewAction(R.string.use_disk, closes = true) { useDisk() },
            ReviewAction(
                if (file.conflict != null) R.string.keep_mine else R.string.save,
                isMain = true,
                closes = true,
            ) { keepMine() },
        )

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
    override fun undo() {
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
}
