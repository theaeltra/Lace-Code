package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.mutableStateListOf
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.editor.DiffChange
import io.github.theaeltra.lacecode.editor.EditorDocument
import io.github.theaeltra.lacecode.editor.compareTexts
import io.github.theaeltra.lacecode.host.Expected
import io.github.theaeltra.lacecode.host.FileVersion
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostFiles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Lines of [source] that take the place of the lines from [first] to [end], which is not included. */
internal class Splice(
    val first: Int,
    val end: Int,
    val source: ByteArray,
    val sourceFirst: Int,
    val sourceEnd: Int,
)

internal typealias Splicer = suspend (base: ByteArray, splice: Splice) -> ByteArray?

/** Keeps the line endings of [base]. Null when it is not a text. */
internal suspend fun spliceText(base: ByteArray, splice: Splice): ByteArray? = withContext(NonCancellable) {
    val document = withContext(Dispatchers.Default) { EditorDocument.open(base, "") } ?: return@withContext null
    try {
        val isDone = document.takeLines(
            document.version,
            splice.first,
            splice.end,
            splice.source,
            splice.sourceFirst,
            splice.sourceEnd,
        )
        if (isDone) document.snapshot()?.bytes else null
    } finally {
        document.close()
    }
}

/** Shows what Git sees as changed in one file, and stages, unstages, or discards parts of it. */
internal class GitReview(
    scope: CoroutineScope,
    private val control: SourceControl,
    private val change: Change,
    private val files: HostFiles,
    private val editors: Editors,
    private val notices: Notices,
    compare: Compare = ::compareTexts,
    private val splice: Splicer = ::spliceText,
) : Review(scope, compare) {
    override val path get() = change.path
    override val oldSide = if (change.group == ChangeGroup.Changes) R.string.side_index else R.string.side_head
    override val newSide = if (change.group == ChangeGroup.Staged) R.string.side_index else R.string.side_working

    private var old: ByteArray? = null
    private var new: ByteArray? = null

    /** What the index had when it was read, so that only exactly that is replaced. */
    private var staged: String? = null

    /** The version of the open text, or of the file when it is not open. */
    private var textVersion: Long? = null
    private var fileVersion: FileVersion? = null

    private val undos = mutableStateListOf<suspend () -> Boolean>()
    override val canUndo get() = undos.isNotEmpty()

    private val openFile get() = editors.open.firstOrNull { it.path == path && it.text != null }

    override suspend fun compareNow() {
        if (change.isSubmodule) return fail(Message(R.string.submodule_changed))
        val root = control.repository?.root ?: return
        val old: ByteArray?
        val new: ByteArray?
        var staged: String? = null
        var textVersion: Long? = null
        var fileVersion: FileVersion? = null
        if (change.group == ChangeGroup.Staged) {
            old = control.git.content(root, change.original ?: path, fromHead = true)?.bytes
            val index = control.git.content(root, path, fromHead = false)
            staged = index?.id
            new = index?.bytes
        } else {
            val base = control.git.content(root, path, fromHead = change.group == ChangeGroup.Merge)
            if (change.group == ChangeGroup.Changes) staged = base?.id
            old = base?.bytes
            val text = openFile?.text
            if (text != null) {
                textVersion = text.version
                new = text.snapshot()?.bytes ?: return
            } else {
                val content = try {
                    files.read(path, MAX_SIZE)
                } catch (error: HostException) {
                    if (error.code != "not_found") throw error
                    null
                }
                fileVersion = content?.version
                new = content?.bytes
            }
        }
        if (!show(old ?: ByteArray(0), new ?: ByteArray(0), notText = R.string.file_is_binary)) return
        this.old = old
        this.new = new
        this.staged = staged
        this.textVersion = textVersion
        this.fileVersion = fileVersion
    }

    override fun actions(change: DiffChange): List<ReviewAction> {
        if (old == null || new == null) return emptyList()
        return when (this.change.group) {
            ChangeGroup.Merge -> emptyList()
            ChangeGroup.Staged -> listOf(ReviewAction(R.string.unstage) { unstage(change) })
            ChangeGroup.Changes -> listOf(
                ReviewAction(R.string.discard) { discard(change) },
                ReviewAction(R.string.stage) { stage(change) },
            )
        }
    }

    override val fileActions: List<ReviewAction>
        get() = when (change.group) {
            ChangeGroup.Staged ->
                listOf(ReviewAction(R.string.unstage_file, isMain = true, closes = true) { control.unstage(all) })
            ChangeGroup.Merge ->
                listOf(ReviewAction(R.string.mark_resolved, isMain = true, closes = true) { control.stage(all) })
            ChangeGroup.Changes -> listOf(
                ReviewAction(R.string.discard_file, closes = true) { control.discard(all) },
                ReviewAction(R.string.stage_file, isMain = true, closes = true) { control.stage(all) },
            )
        }

    private val all get() = listOf(change)

    /** Then the whole file can be handed to Git, which also takes its mode along. */
    private val isOnlyChange get() = diff?.changes?.size == 1 && openFile?.isDirty != true

    fun stage(change: DiffChange) {
        val index = old ?: return
        val source = new ?: return
        if (isOnlyChange) return control.stage(all)
        replaceIndex(R.string.staging, index, Splice(change.oldStart, change.oldEnd, source, change.newStart, change.newEnd))
    }

    fun unstage(change: DiffChange) {
        val index = new ?: return
        val source = old ?: return
        if (diff?.changes?.size == 1) return control.unstage(all)
        replaceIndex(R.string.unstaging, index, Splice(change.newStart, change.newEnd, source, change.oldStart, change.oldEnd))
    }

    private fun replaceIndex(label: Int, index: ByteArray, part: Splice) {
        val root = control.repository?.root ?: return
        val expected = staged
        control.act(label, isElsewhere = true) {
            val content = splice(index, part)
            if (content != null) control.git.stageContent(root, path, expected, content)
            load()
        }
    }

    /** Puts the staged lines back into the open text, or else into the file. */
    fun discard(change: DiffChange) {
        val index = old ?: return
        val content = new ?: return
        val part = Splice(change.newStart, change.newEnd, index, change.oldStart, change.oldEnd)
        val file = openFile
        scope.launch {
            try {
                if (file != null) discardInText(file, part) else discardInFile(content, part)
            } catch (error: HostException) {
                notices.show(Message.reason(error))
            }
            load()
            control.refresh()
        }
    }

    private suspend fun discardInText(file: OpenFile, part: Splice) {
        val text = file.text ?: return
        val version = textVersion ?: return
        val wasSaved = !file.isDirty
        if (!text.takeLines(version, part.first, part.end, part.source, part.sourceFirst, part.sourceEnd)) return
        val after = text.version
        undos.add {
            val isSame = file.text === text && text.version == after
            if (isSame) {
                text.undo()
                editors.onReplaced(file)
                if (wasSaved) editors.save(file)
            }
            isSame
        }
        editors.onReplaced(file)
        if (wasSaved) editors.save(file)
    }

    private suspend fun discardInFile(content: ByteArray, part: Splice) {
        val version = fileVersion ?: return
        val changed = splice(content, part) ?: return
        val after = files.write(path, changed, Expected.Version(version))
        undos.add {
            files.write(path, content, Expected.Version(after))
            true
        }
    }

    override fun undo() {
        val last = undos.removeLastOrNull() ?: return
        scope.launch {
            try {
                // Older steps do not fit any more either.
                if (!last()) undos.clear()
            } catch (error: HostException) {
                undos.clear()
                notices.show(Message.reason(error))
            }
            load()
            control.refresh()
        }
    }
}
