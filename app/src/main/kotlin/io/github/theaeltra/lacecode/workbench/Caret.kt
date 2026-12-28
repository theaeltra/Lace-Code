package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.editor.CodeSymbol
import io.github.theaeltra.lacecode.editor.EditorDocument
import io.github.theaeltra.lacecode.editor.pathTo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Where the cursor is in the shown file. Only for the main thread. */
internal class Caret(private val scope: CoroutineScope) {
    /** Null when no text is shown. */
    var place by mutableStateOf<LineTarget?>(null)
        private set

    /** The symbols around the cursor, from the outside in. */
    var symbols by mutableStateOf(emptyList<CodeSymbol>())
        private set

    private var document: EditorDocument? = null
    private var listed = emptyList<CodeSymbol>()
    private var revision: Long? = null
    private var listing: Job? = null

    /** Called after each change of the text, the cursor, or the symbols. */
    fun update(document: EditorDocument?) {
        if (document !== this.document) {
            this.document = document
            listing?.cancel()
            listed = emptyList()
            revision = null
        }
        place = document?.let { LineTarget(it.caretLine, it.caretCharacter) }
        symbols = pathTo(listed, document?.symbolIndex ?: -1)
        if (document == null || document.outlineRevision == revision) return
        revision = document.outlineRevision
        listing?.cancel()
        listing = scope.launch {
            val outline = document.outline()
            listed = outline.symbols
            symbols = pathTo(listed, outline.current)
        }
    }
}
