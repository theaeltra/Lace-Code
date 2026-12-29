package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.mutableStateListOf
import io.github.theaeltra.lacecode.editor.DiffChange
import io.github.theaeltra.lacecode.editor.EditedText
import io.github.theaeltra.lacecode.host.Expected
import io.github.theaeltra.lacecode.host.FileVersion
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostFiles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** A review whose newer side can be the file as it is now: the open text, or else the file on the disk. */
internal abstract class WorkingReview(
    scope: CoroutineScope,
    protected val files: HostFiles,
    protected val editors: Editors,
    protected val notices: Notices,
    compare: Compare,
    protected val splice: Splicer,
) : Review(scope, compare) {
    /** What was compared, so that only exactly that is replaced. [bytes] is null when there is no file. */
    protected class Working(val bytes: ByteArray?, val textVersion: Long?, val fileVersion: FileVersion?)

    private val undos = mutableStateListOf<suspend () -> Boolean>()
    override val canUndo get() = undos.isNotEmpty()

    protected val openFile get() = editors.open.firstOrNull { it.path == path && it.text != null }

    /** Null when the text was closed meanwhile. */
    protected suspend fun readWorking(): Working? {
        val text = openFile?.text
        if (text != null) {
            val version = text.version
            return text.snapshot()?.let { Working(it.bytes, version, null) }
        }
        val content = try {
            files.read(path, MAX_SIZE)
        } catch (error: HostException) {
            if (error.code != "not_found") throw error
            null
        }
        return Working(content?.bytes, null, content?.version)
    }

    /** Puts the lines of [old] back into the open text, or else into the file. */
    protected fun takeBack(change: DiffChange, old: ByteArray, working: Working) = replace {
        val part = Splice(change.newStart, change.newEnd, old, change.oldStart, change.oldEnd)
        val file = openFile
        if (file != null) {
            replaceText(file, working) { text, version ->
                text.takeLines(version, part.first, part.end, part.source, part.sourceFirst, part.sourceEnd)
            }
        } else {
            val content = working.bytes ?: return@replace
            replaceFile(working, splice(content, part) ?: return@replace)
        }
    }

    /** Puts all of [old] back into the open text, or else into the file. */
    protected fun takeAllBack(old: ByteArray, working: Working) = replace {
        val file = openFile
        if (file != null) {
            replaceText(file, working) { text, version -> text.version == version && text.reload(old, saved = false) }
        } else {
            replaceFile(working, old)
        }
    }

    private suspend fun replaceText(file: OpenFile, working: Working, change: (EditedText, Long) -> Boolean) {
        val text = file.text ?: return
        val version = working.textVersion ?: return
        val wasSaved = !file.isDirty
        if (!change(text, version)) return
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

    private suspend fun replaceFile(working: Working, content: ByteArray) {
        val before = working.bytes ?: return
        val version = working.fileVersion ?: return
        val after = files.write(path, content, Expected.Version(version))
        undos.add {
            files.write(path, before, Expected.Version(after))
            true
        }
    }

    override fun undo() {
        val last = undos.removeLastOrNull() ?: return
        replace {
            var isDone = false
            try {
                isDone = last()
            } finally {
                // Older steps do not fit any more either.
                if (!isDone) undos.clear()
            }
        }
    }

    private fun replace(work: suspend () -> Unit) {
        scope.launch {
            try {
                work()
            } catch (error: HostException) {
                notices.show(Message.reason(error))
            }
            load()
            onReplaced()
        }
    }

    /** Called after a change of the open text or of the file. */
    protected open fun onReplaced() {}
}
