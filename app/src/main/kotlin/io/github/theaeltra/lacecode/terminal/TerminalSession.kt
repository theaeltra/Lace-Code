package io.github.theaeltra.lacecode.terminal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostTerminals
import io.github.theaeltra.lacecode.host.TerminalEnd
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal sealed interface SessionEnd {
    data class Exited(val code: Int?, val signal: Int?) : SessionEnd

    /** The host does not know it any more, for example because Android stopped Termux. */
    data object Gone : SessionEnd
}

/** What a session tells its owner, always on the main thread. */
internal interface SessionEvents {
    /** A program put [text] on the clipboard. */
    fun onCopied(text: String)

    /** The user pressed Enter, so another program may run soon. */
    fun onEntered()

    /** The program ended, or the host lost it. */
    fun onEnded(session: TerminalSession)
}

/**
 * One terminal of the host and the app's picture of it. The program runs on while the app is not attached. Only for
 * the main thread, and [scope] must run there.
 *
 * [isRestored]: it was opened before, so its old output may have been drawn for another size.
 * [command]: what an agent runs in it. Null when it has the user's shell.
 */
internal class TerminalSession(
    private val scope: CoroutineScope,
    private val terminals: HostTerminals,
    val id: String,
    val grid: TerminalGrid,
    private val events: SessionEvents,
    private val isRestored: Boolean = false,
    val command: String? = null,
) {
    private data class Size(val rows: Int, val columns: Int, val cellWidth: Int, val cellHeight: Int)

    var process by mutableStateOf<String?>(null)
    var directory: HostPath? = null
    val name get() = command ?: process

    /** Something other than the shell runs in it. */
    var isBusy = false

    /** Set by the program. Empty when it did not. */
    var title by mutableStateOf("")
        private set
    var end by mutableStateOf<SessionEnd?>(null)
        private set

    /** Several lines that wait for the user's consent, because the program would run each of them at once. */
    var pasteQuestion by mutableStateOf<String?>(null)

    /** Called on a worker thread after new output. */
    @Volatile
    var onOutput: (() -> Unit)? = null

    /** Typed when the program shows its first output. */
    @Volatile
    var firstInput: ByteArray? = null

    private var size: Size? = null
    private var sizing: Job? = null
    private var attaching: Job? = null
    private var isAttached = false
    private var wasAttached = false

    @Volatile
    private var keys = Channel<ByteArray>(Channel.UNLIMITED)

    /** Guards [turn], so that late output of an older attachment is not shown twice. */
    private val lock = Any()
    private var turn = 0
    private val isHeld = AtomicBoolean()

    /** Sends typed keys. They are dropped while the connection is lost, so that they do not arrive by surprise. */
    fun send(input: ByteArray) {
        if (input.isEmpty() || end != null || wasAttached && !isAttached) return
        keys.trySend(input)
        if (input.last() == '\r'.code.toByte()) events.onEntered()
    }

    /** The view has room for this many cells. The first call connects the terminal. */
    fun resize(rows: Int, columns: Int, cellWidth: Int, cellHeight: Int) {
        val wanted = Size(rows, columns, cellWidth, cellHeight)
        if (wanted == size) return
        val isFirst = size == null
        size = wanted
        if (isFirst) {
            fit(wanted)
            connect()
            return
        }
        // The keyboard changes the size on every frame while it moves.
        sizing?.cancel()
        sizing = scope.launch {
            delay(SETTLE_MS)
            fit(wanted)
            if (isAttached) sendSize(wanted.rows, wanted.columns)
        }
    }

    private fun fit(size: Size) = grid.resize(size.rows, size.columns, size.cellWidth, size.cellHeight)

    private suspend fun sendSize(rows: Int, columns: Int) {
        try {
            terminals.resize(id, rows, columns)
        } catch (_: HostException) {
            // Sent again after the next attachment.
        }
    }

    /** Attaches to a new connection. Does nothing before the view gave a size. */
    fun connect() {
        if (size == null || end != null) return
        val old = attaching
        attaching = scope.launch {
            old?.cancelAndJoin()
            try {
                while (true) {
                    when (val result = attach()) {
                        is TerminalEnd.Exited -> finish(SessionEnd.Exited(result.code, result.signal))
                        TerminalEnd.Replaced -> Unit
                        TerminalEnd.Behind -> continue
                    }
                    break
                }
            } catch (error: HostException) {
                if (error.code == "not_found") finish(SessionEnd.Gone)
            } finally {
                isAttached = false
                if (wasAttached) keys = Channel(Channel.UNLIMITED)
            }
        }
    }

    private suspend fun attach(): TerminalEnd {
        val (mine, offset) = synchronized(lock) { ++turn to grid.offset }
        return terminals.attach(
            id,
            offset,
            keys,
            onStart = { start, seen ->
                synchronized(lock) {
                    if (mine == turn) {
                        val isLost = grid.attached(start, seen)
                        scope.launch { if (mine == turn) onAttached(isLost || isRestored && !wasAttached) }
                    }
                }
            },
            sink = { output -> take(mine, output) },
        )
    }

    private suspend fun onAttached(needsRedraw: Boolean) {
        isAttached = true
        wasAttached = true
        val size = size ?: return
        if (needsRedraw) {
            // A program draws its screen again only when the size changes.
            sendSize(if (size.rows > TerminalScreen.MIN_ROWS) size.rows - 1 else size.rows + 1, size.columns)
        }
        sendSize(size.rows, size.columns)
    }

    private fun take(mine: Int, output: ByteArray) {
        val notices = synchronized(lock) {
            if (mine != turn) return
            grid.feed(output)
            val replies = grid.replies()
            if (replies.isNotEmpty()) keys.trySend(replies)
            grid.notices()
        }
        firstInput?.let {
            firstInput = null
            keys.trySend(it)
        }
        if (notices.title != null || notices.copied != null) {
            scope.launch {
                notices.title?.let { title = it }
                notices.copied?.let(events::onCopied)
            }
        }
        if (grid.release() >= 0 && isHeld.compareAndSet(false, true)) scope.launch { releaseLater() }
        onOutput?.invoke()
    }

    /** A program can hold its output back until a picture is complete, but not for long. */
    private suspend fun releaseLater() {
        do {
            while (true) {
                val wait = grid.release()
                if (wait < 0) break
                delay(wait)
            }
            isHeld.set(false)
            // More may have been held back just before.
        } while (grid.release() >= 0 && isHeld.compareAndSet(false, true))
        onOutput?.invoke()
    }

    /** Forgets the terminal here. The program is not touched. */
    fun detach() {
        attaching?.cancel()
        sizing?.cancel()
        synchronized(lock) { turn++ }
        onOutput = null
        grid.close()
    }

    /** The host does not list it any more. */
    fun onGone() {
        if (end == null) finish(SessionEnd.Gone)
    }

    private fun finish(end: SessionEnd) {
        this.end = end
        isBusy = false
        events.onEnded(this)
    }

    private companion object {
        const val SETTLE_MS = 150L
    }
}
