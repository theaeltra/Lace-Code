package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.editor.EditedText
import io.github.theaeltra.lacecode.editor.EditorDocument
import io.github.theaeltra.lacecode.host.Expected
import io.github.theaeltra.lacecode.host.FileVersion
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostFiles
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.language.FileEdits
import io.github.theaeltra.lacecode.language.editsOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Null when the edits do not fit [content]. */
internal typealias ContentEditor = suspend (content: ByteArray, edits: JSONArray) -> ByteArray?

internal suspend fun editContent(content: ByteArray, edits: JSONArray): ByteArray? =
    withContext(NonCancellable + Dispatchers.Default) {
        EditorDocument.open(content, "")?.use { text ->
            if (text.applyEdits(text.version, edits)) text.snapshot()?.bytes else null
        }
    }

/**
 * Makes the changes of a language server in open and closed files. Nothing is
 * changed when one of them does not fit any more. Only for the main thread.
 */
internal class LanguageEdits(
    private val scope: CoroutineScope,
    private val root: HostPath,
    private val files: HostFiles,
    private val editors: Editors,
    private val notices: Notices,
    /** The version of the text that the server has. */
    private val told: (OpenFile) -> Long?,
    private val edit: ContentEditor = ::editContent,
) {
    private class Closed(val path: HostPath, val before: ByteArray, val after: ByteArray, val version: FileVersion)

    private class Written(val path: HostPath, val before: ByteArray, val version: FileVersion)

    suspend fun apply(change: JSONObject): Boolean {
        val all = editsOf(change)?.filter { it.edits.length() > 0 } ?: return refuse(R.string.edit_not_supported)
        if (all.any { !it.path.isIn(root) }) return refuse(R.string.edit_outside)
        if (all.isEmpty()) return true
        val (open, closed) = all.partition { opened(it) != null }
        try {
            val prepared = closed.map { prepare(it) ?: return refuse(R.string.edit_is_old) }
            // From here to the last open text nothing can come in between.
            val texts = open.map { edits ->
                val file = opened(edits) ?: return refuse(R.string.edit_is_old)
                val version = edits.version ?: told(file) ?: file.text?.version.takeIf { !file.isDirty }
                if (file.text?.version != version) return refuse(R.string.edit_is_old)
                file to edits
            }
            val changed = mutableListOf<Pair<OpenFile, EditedText>>()
            for ((file, edits) in texts) {
                val text = file.text ?: continue
                if (!text.applyEdits(text.version, edits.edits)) {
                    changed.forEach { (_, earlier) -> earlier.undo() }
                    changed.forEach { (earlier, _) -> editors.onReplaced(earlier) }
                    return refuse(R.string.edit_is_old)
                }
                changed += file to text
            }
            changed.forEach { (file, _) -> editors.onReplaced(file) }
            write(prepared, changed.map { (file, text) -> Triple(file, text, text.version) })
            return true
        } catch (error: HostException) {
            notices.show(Message(R.string.edit_failed, Message.reason(error)))
            return false
        }
    }

    private fun opened(edits: FileEdits) = editors.open.firstOrNull { it.path == edits.path && it.text != null }

    private suspend fun prepare(edits: FileEdits): Closed? {
        val content = files.read(edits.path, Editors.MAX_SIZE)
        val after = edit(content.bytes, edits.edits) ?: return null
        return Closed(edits.path, content.bytes, after, content.version)
    }

    private suspend fun write(prepared: List<Closed>, changed: List<Triple<OpenFile, EditedText, Long>>) {
        val written = mutableListOf<Written>()
        var problem: Message? = null
        for (file in prepared) {
            try {
                val version = files.write(file.path, file.after, Expected.Version(file.version))
                written += Written(file.path, file.before, version)
            } catch (error: HostException) {
                problem = Message(
                    R.string.could_not_save,
                    HostText.display(file.path.name),
                    Message.reason(error),
                )
                break
            }
        }
        if (prepared.isEmpty()) return
        editors.check(written.map { it.path })
        val message = problem ?: Message(R.string.changed_files, changed.size + written.size)
        notices.show(message, NoticeAction(R.string.undo) { scope.launch { undo(written, changed) } })
    }

    /** What was changed again since then stays as it is. */
    private suspend fun undo(written: List<Written>, changed: List<Triple<OpenFile, EditedText, Long>>) {
        for ((file, text, version) in changed) {
            if (file.text !== text || text.version != version) continue
            text.undo()
            editors.onReplaced(file)
        }
        for (file in written) {
            try {
                files.write(file.path, file.before, Expected.Version(file.version))
            } catch (error: HostException) {
                notices.show(Message(R.string.could_not_undo, Message.reason(error)))
            }
        }
        editors.check(written.map { it.path })
    }

    private fun refuse(reason: Int): Boolean {
        notices.show(Message(reason))
        return false
    }
}
