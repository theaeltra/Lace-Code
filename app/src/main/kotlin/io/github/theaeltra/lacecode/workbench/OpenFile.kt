package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.editor.EditedText
import io.github.theaeltra.lacecode.editor.ScrollPlace
import io.github.theaeltra.lacecode.host.FileVersion
import io.github.theaeltra.lacecode.host.HostPath
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex

/** The file on disk is no longer the one that was opened. */
internal enum class Conflict { Changed, Deleted }

internal sealed interface Content {
    data object Waiting : Content

    data object Loading : Content

    class Ready(val text: EditedText) : Content

    class Problem(val message: Message, val canRetry: Boolean) : Content
}

/** A place as compilers write it. Both numbers start at 1. */
internal data class LineTarget(val line: Int, val column: Int)

/** One tab. Only for the main thread. */
internal class OpenFile(val id: String, path: HostPath, preview: Boolean) {
    var path by mutableStateOf(path)

    /** Replaced by the next file that is only looked at. */
    var isPreview by mutableStateOf(preview)
    var content by mutableStateOf<Content>(Content.Waiting)
    var isDirty by mutableStateOf(false)

    /** Shows Markdown as a page instead of its text. */
    var isRendered by mutableStateOf(false)
    var isSaving by mutableStateOf(false)
    var conflict by mutableStateOf<Conflict?>(null)

    /** Raised when the text was replaced from outside the view. */
    var revision by mutableIntStateOf(0)

    /** The version on disk that the text started from. Null when there is none. */
    var version: FileVersion? = null

    /** The version the user was told about in a conflict. */
    var onDisk: FileVersion? = null

    /** Where to continue once the content is there. */
    var anchor = 0
    var head = 0
    var place: ScrollPlace? = null

    /** Where to put the cursor as soon as the text is shown. */
    var target: LineTarget? = null

    /** Reading, saving, and moving this file take turns. */
    val lock = Mutex()

    var backupJob: Job? = null

    /** The version of the text that is in the app storage. */
    var backedUp: Long? = null

    val text get() = (content as? Content.Ready)?.text
}
