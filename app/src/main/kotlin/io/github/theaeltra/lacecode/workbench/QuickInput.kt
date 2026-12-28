package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import io.github.theaeltra.lacecode.editor.CodeSymbol
import io.github.theaeltra.lacecode.editor.Outline
import io.github.theaeltra.lacecode.host.FoundFile
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostSearch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** What the first characters of the text ask for, as in VS Code. */
internal sealed interface QuickQuery {
    data class Commands(val words: List<String>) : QuickQuery

    /** Definitions in the active file. */
    data class Symbols(val name: String) : QuickQuery

    /** Both start at 1. 0 when nothing was typed. */
    data class Line(val line: Int, val column: Int) : QuickQuery

    /** `main.rs:12:3` also names the place in the file. */
    data class Files(val name: String, val line: Int, val column: Int) : QuickQuery
}

private val PLACE = Regex("(.*?)(?::(\\d{0,9}))?(?::(\\d{0,9}))?")

internal fun parseQuick(text: String): QuickQuery {
    if (text.startsWith('>')) {
        return QuickQuery.Commands(text.drop(1).split(' ').filter { it.isNotEmpty() })
    }
    if (text.startsWith('@')) return QuickQuery.Symbols(text.drop(1).trim())
    val (name, line, column) = PLACE.matchEntire(text.trim())?.destructured
        ?: return QuickQuery.Files(text.trim(), 0, 0)
    val isLine = text.startsWith(':') && name.isEmpty()
    return if (isLine) {
        QuickQuery.Line(line.toIntOrNull() ?: 0, column.toIntOrNull() ?: 0)
    } else {
        QuickQuery.Files(name, line.toIntOrNull() ?: 0, column.toIntOrNull() ?: 0)
    }
}

/**
 * The input at the top of the screen: files, commands, symbols, and lines. It lives until it is closed. Only for
 * the main thread. [recent] are the files used last, the newest first.
 */
internal class QuickInput(
    parent: CoroutineScope,
    private val search: HostSearch,
    val root: HostPath?,
    private val recent: List<HostPath>,
    start: String,
    private val outline: suspend () -> Outline = { Outline(emptyList(), -1) },
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext.job))

    var text by mutableStateOf(TextFieldValue(start, TextRange(start.length)))
        private set
    var files by mutableStateOf(recent.map { FoundFile(it) })
        private set
    var isLoading by mutableStateOf(root != null)
        private set
    var problem by mutableStateOf<Message?>(null)
        private set

    /** Null until they were asked for and are there. */
    var symbols by mutableStateOf<List<CodeSymbol>?>(null)
        private set

    /** The choice that Enter takes. */
    var selected by mutableIntStateOf(0)

    /** Reads the names again, because files may have come or gone. Typing does not stop this. */
    private val all = root?.let { scope.async { search.files(it, "", LIMIT, refresh = true) } }
    private var looking: Job? = null
    private var listing: Job? = null

    init {
        look()
    }

    fun onTyped(value: TextFieldValue) {
        val isSame = value.text == text.text
        text = value
        if (isSame) return
        selected = 0
        look()
    }

    fun stop() = scope.cancel()

    private fun look() {
        looking?.cancel()
        val asked = parseQuick(text.text)
        if (asked is QuickQuery.Symbols && listing == null) listing = scope.launch { list() }
        val query = asked as? QuickQuery.Files ?: return
        val folder = root ?: return
        val names = all ?: return
        looking = scope.launch {
            try {
                val first = names.await()
                files = if (query.name.isEmpty()) {
                    val used = recent.toSet()
                    recent.map { FoundFile(it) } + first.filter { it.path !in used }
                } else {
                    search.files(folder, query.name, LIMIT, refresh = false)
                }
                problem = null
            } catch (error: HostException) {
                problem = Message.reason(error)
            }
            isLoading = false
        }
    }

    private suspend fun list() {
        val outline = outline()
        symbols = outline.symbols
        // Starts at the symbol around the cursor.
        if (parseQuick(text.text) == QuickQuery.Symbols("")) selected = maxOf(0, outline.current)
    }

    private companion object {
        const val LIMIT = 100
    }
}
