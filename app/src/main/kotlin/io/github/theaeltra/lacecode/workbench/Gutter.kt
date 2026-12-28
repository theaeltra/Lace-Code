package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.editor.EditedText
import io.github.theaeltra.lacecode.host.GitBlob
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostPath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Marks the lines of the visible file that differ from what Git has staged.
 * [staged] reads that version, null when there is none. [redraw] shows new marks.
 */
internal class Gutter(
    private val scope: CoroutineScope,
    private val staged: suspend (HostPath) -> GitBlob?,
    private val redraw: () -> Unit,
) {
    private var file: OpenFile? = null
    private var job: Job? = null
    private var base: GitBlob? = null

    /** The file that [base] belongs to, null when it has to be read again. */
    private var path: HostPath? = null

    // What was compared last.
    private var text: EditedText? = null
    private var version = -1L
    private var compared: GitBlob? = null

    /** The text changed, or another file is shown. */
    fun onChanged(file: OpenFile?) {
        this.file = file
        val text = file?.text ?: return
        if (text === this.text && text.version == version && file.path == path) return
        if (job?.isActive == true && path == null && text === this.text) return
        update(file.path, text)
    }

    /** Something may have been staged or committed. */
    fun onRefreshed() {
        path = null
        val file = file ?: return
        update(file.path, file.text ?: return)
    }

    private fun update(wanted: HostPath, text: EditedText) {
        job?.cancel()
        job = scope.launch {
            if (wanted == path) {
                delay(PAUSE_MS)
            } else {
                base = try {
                    staged(wanted)?.takeIf { it.bytes.size <= Review.MAX_SIZE }
                } catch (_: HostException) {
                    // The marks stay as they are until the next refresh.
                    return@launch
                }
                path = wanted
            }
            val isSameBase = text === this@Gutter.text && base?.id == compared?.id
            val current = text.version
            if (isSameBase && (base == null || current == version)) {
                version = current
                return@launch
            }
            text.showChanges(base?.bytes)
            this@Gutter.text = text
            version = current
            compared = base
            redraw()
        }
    }

    private companion object {
        const val PAUSE_MS = 300L
    }
}
