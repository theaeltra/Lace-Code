package io.github.theaeltra.lacecode.workbench

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.AgentState
import io.github.theaeltra.lacecode.agent.BUILT_IN_AGENT
import io.github.theaeltra.lacecode.agent.ChangeKind
import io.github.theaeltra.lacecode.agent.ChangedFile
import io.github.theaeltra.lacecode.agent.ImageContext
import io.github.theaeltra.lacecode.agent.Permission
import io.github.theaeltra.lacecode.agent.PermissionOption
import io.github.theaeltra.lacecode.agent.PromptContext
import io.github.theaeltra.lacecode.agent.Question
import io.github.theaeltra.lacecode.agent.SignIn
import io.github.theaeltra.lacecode.agent.Transcript
import io.github.theaeltra.lacecode.agent.TurnEnd
import io.github.theaeltra.lacecode.agent.UserMessage
import io.github.theaeltra.lacecode.agent.promptOf
import io.github.theaeltra.lacecode.agent.secretOf
import io.github.theaeltra.lacecode.host.AgentEnd
import io.github.theaeltra.lacecode.host.AgentEntry
import io.github.theaeltra.lacecode.host.HostAgents
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostFiles
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostText
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** The command of the agent panel. It has to speak the Agent Client Protocol. */
internal const val DEFAULT_PANEL_AGENT = BUILT_IN_AGENT

/** Splits a command line into arguments. Quotes keep blanks together, and nothing else is special. */
internal fun words(line: String): List<String> {
    val words = mutableListOf<String>()
    val word = StringBuilder()
    var isInside = false
    var quote: Char? = null
    for (character in line) {
        when {
            quote != null -> if (character == quote) quote = null else word.append(character)
            character == '\'' || character == '"' -> {
                quote = character
                isInside = true
            }
            !character.isWhitespace() -> {
                word.append(character)
                isInside = true
            }
            isInside -> {
                words += word.toString()
                word.setLength(0)
                isInside = false
            }
        }
    }
    if (isInside) words += word.toString()
    return words
}

/** The name of the built-in agent's only way to sign in. */
private const val KEY_METHOD = "key"

internal enum class Decision { Kept, Reverted }

/** A message that is being changed. [draft] is what was in the input before. */
internal class Edit(val message: UserMessage, val draft: TextFieldValue)

internal class AgentSession(entry: AgentEntry) {
    /** Empty until the host knows the conversation. */
    val id get() = entry.id
    val isNew get() = id.isEmpty()
    val transcript = Transcript()

    /** What the host said about the session when it was last asked. */
    var entry by mutableStateOf(entry)
        internal set
    var draft by mutableStateOf(TextFieldValue())
    var isSending by mutableStateOf(false)
        internal set

    /** The message that is on its way. It returns to the draft when it does not arrive. */
    var pending by mutableStateOf<String?>(null)
        internal set

    /** The message that the next one takes the place of. */
    var editing by mutableStateOf<Edit?>(null)
        internal set

    /** The request whose answer is on its way. */
    var answering by mutableStateOf<Long?>(null)
        internal set

    /** What the user decided about changed files, by the turn and the path. Only remembered while the app runs. */
    val decisions = mutableStateMapOf<Pair<Long, String>, Decision>()

    val isBuiltIn get() = entry.command == listOf(BUILT_IN_AGENT)

    /** While the agent is being started for it, so that a missing sign-in on the way is not shown as a failure. */
    var isWaking by mutableStateOf(false)
        internal set

    internal val opening = Mutex()
    internal var wasPrepared = false

    /** Given up before the host had opened it. */
    internal var isAbandoned = false
    internal var following: Job? = null
    internal var sending: Job? = null

    /** How often the agent changed its state. Raised as well when following ends. */
    internal val changes = MutableStateFlow(0)

    val isLoaded get() = transcript.last > 0
    val hasBegun get() = !isNew && isSending || transcript.items.any { it is UserMessage }
    val title get() = transcript.title ?: entry.title
    val isRunning get() = if (isLoaded) transcript.isRunning else entry.isRunning
    val isWaiting get() = if (isLoaded) transcript.waiting.isNotEmpty() else entry.waiting > 0

    /** Opened for the built-in agent, but nothing was ever sent. The next conversation takes it over. */
    val isUnused
        get() = isBuiltIn && !isNew && title == null && !isSending && !hasBegun && !isRunning && !isWaiting
}

/**
 * The agent sessions of a project. They live in the host, so they go on when the app is closed.
 *
 * Only for the main thread.
 */
internal class Agents(
    private val scope: CoroutineScope,
    private val agents: HostAgents,
    private val root: HostPath,
    private val files: HostFiles,
    private val editors: Editors,
    private val notices: Notices,
    private val isTrusted: () -> Boolean,
    private val command: () -> String,
    private val openTerminal: (String) -> Unit,
    /** The keys for the built-in agent. Null when there are none. */
    private val secret: suspend () -> JSONObject? = { null },
    /** Renews keys that end soon. Learns whether a turn runs, which still needs the old ones. */
    private val renewKeys: suspend (Boolean) -> Unit = {},
    /** Does one step in the browser for an agent, and returns what the page looks like then. */
    private val browse: suspend (JSONObject) -> JSONObject = { JSONObject().put("error", "There is no browser here.") },
    /** An agent started or stopped a command in a terminal. Also called for what happened long ago. */
    private val onTerminals: () -> Unit = {},
) {
    /** The latest first. */
    val sessions = mutableStateListOf<AgentSession>()

    /** The conversation that has not begun. It keeps its draft while others are open. */
    private var fresh = blank()

    /** The conversation on the screen. */
    var active by mutableStateOf(fresh)
        private set

    /** Whether the earlier conversations are shown instead. */
    var isListed by mutableStateOf(false)
        private set
    var isOpen by mutableStateOf(false)

    /** The arguments that start the agent of the next conversation. */
    val nextCommand get() = words(command())
    val isNextBuiltIn get() = nextCommand == listOf(BUILT_IN_AGENT)
    val needsAnswer get() = sessions.any { it.isWaiting }

    /** Goes with the next message, in whichever conversation that is. */
    val context = mutableStateListOf<PromptContext>()

    fun attach(item: PromptContext) {
        if (item !in context) context += item
    }

    fun detach(item: PromptContext) {
        context -= item
    }

    /** The keys changed, and the built-in agent still has the old ones. */
    private var hasOldKeys = false

    private var hasListed = false

    /** Steps in the browser, by the conversation and the request. */
    private val browsing = HashMap<Pair<String, Long>, Job>()

    /** Keeps a new session from being missed by a list that was asked for before. */
    private val turns = Mutex()

    fun onConnected() {
        scope.launch {
            list()
            for (session in sessions.toList()) {
                if (session.isLoaded || session === active || session.isRunning || session.isWaiting) follow(session)
            }
        }
    }

    fun refresh() {
        scope.launch { list() }
    }

    private suspend fun list() = turns.withLock {
        val entries = try {
            agents.list(root)
        } catch (_: HostException) {
            // What is known stays, and the banner tells about a lost connection.
            return@withLock
        }
        val known = sessions.associateBy { it.id }
        val listed = entries.map { entry -> known[entry.id]?.also { it.entry = entry } ?: AgentSession(entry) }
        hasListed = true
        sessions.clear()
        sessions += listed
        for (session in setOf(active, fresh)) if (!session.isNew && session !in listed) replace(session)
    }

    private fun blank(draft: TextFieldValue = TextFieldValue()) =
        AgentSession(AgentEntry("", root, emptyList(), null, "stopped", false, 0, 0)).also { it.draft = draft }

    private fun replace(session: AgentSession) {
        if (session !== active && session !== fresh) return
        if (session === fresh || fresh.draft.text.isBlank()) fresh = blank(session.draft)
        if (session === active) active = fresh
    }

    fun showList() {
        isListed = true
        refresh()
    }

    fun closeList() {
        isListed = false
    }

    fun open(session: AgentSession) {
        active = session
        isListed = false
        follow(session)
    }

    /** Shows an empty conversation. The agent learns of it when something is typed. */
    fun start() {
        isListed = false
        if (fresh.hasBegun) fresh = blank()
        active = fresh
    }

    /** Lets the agent start while the first message is being typed, because starting can take minutes. */
    fun prepare(session: AgentSession) {
        if (!session.isNew || session.wasPrepared || !isTrusted()) return
        session.wasPrepared = true
        attempt(R.string.could_not_start_agent) {
            create(session)
            if (session.isAbandoned) delete(session) else if (session.isBuiltIn) makeReady(session)
        }
    }

    private suspend fun create(session: AgentSession) = session.opening.withLock {
        if (!session.isNew) return@withLock
        val words = nextCommand
        if (isNextBuiltIn && !hasListed) list()
        turns.withLock {
            val unused = sessions.indexOfFirst { it.isUnused && !it.isLoaded && it.entry.command == words }
            if (unused >= 0) {
                session.entry = sessions[unused].entry
                sessions[unused] = session
            } else {
                val id = agents.open(root, words)
                session.entry = AgentEntry(id, root, words, null, "starting", false, 0, System.currentTimeMillis())
                sessions.add(0, session)
            }
        }
        follow(session)
    }

    /** A conversation that has not begun moves to the agent that was chosen now. */
    fun onAgentChosen() {
        val session = fresh
        if (!session.wasPrepared || session.isSending || session.hasBegun) return
        if (!session.isNew && session.entry.command == nextCommand) return
        replace(session)
        if (session.isNew) session.isAbandoned = true else delete(session)
    }

    /** Sends the draft. When a message is being changed, the draft takes its place. */
    fun send(session: AgentSession) {
        val text = session.draft.text.trim()
        if (text.isEmpty() || !isFree(session)) return
        val attached = context.toList()
        val edit = session.editing
        session.draft = TextFieldValue()
        deliver(session, text, attached, edit?.message) { hasArrived ->
            if (hasArrived) {
                context.removeAll(attached)
                if (edit != null && session.draft.text.isBlank()) session.draft = edit.draft
            } else {
                // The message is gone already, so nothing is being changed any more.
                if (edit != null && session.editing == null) session.draft = edit.draft
                giveBack(session, text)
            }
        }
    }

    /** Puts a message into the input again. Nothing is taken back before it is sent. */
    fun edit(session: AgentSession, message: UserMessage) {
        if (!isFree(session) || !session.transcript.canRewind) return
        stopEditing(session)
        session.editing = Edit(message, session.draft)
        session.draft = TextFieldValue(message.text, TextRange(message.text.length))
        message.stored.forEach(::attach)
    }

    fun stopEditing(session: AgentSession) {
        val edit = session.editing ?: return
        session.editing = null
        session.draft = edit.draft
        context.removeAll(edit.message.stored)
    }

    /** Asks the same once more, in place of the answer that is there. */
    fun sendAgain(session: AgentSession, message: UserMessage) {
        if (!isFree(session) || !session.transcript.canRewind) return
        stopEditing(session)
        deliver(session, message.text, message.stored, message) { hasArrived ->
            if (hasArrived) return@deliver
            giveBack(session, message.text)
            message.stored.forEach(::attach)
        }
    }

    private fun isFree(session: AgentSession) = !session.isSending && !session.isRunning && isTrusted()

    private fun giveBack(session: AgentSession, text: String) {
        val whole = listOf(text, session.draft.text).filter { it.isNotBlank() }.joinToString("\n")
        session.draft = TextFieldValue(whole, TextRange(whole.length))
    }

    /**
     * Unsaved text is saved first, because the agent reads and writes the files on the disk.
     * The agent forgets [replaced] and what came after it. [onEnd] learns whether the message arrived.
     */
    private fun deliver(
        session: AgentSession,
        text: String,
        attached: List<PromptContext>,
        replaced: UserMessage?,
        onEnd: (Boolean) -> Unit,
    ) {
        var hasArrived = false
        session.isSending = true
        session.pending = text
        session.sending = attempt(R.string.could_not_send) {
            if (!saveAll()) return@attempt
            create(session)
            if (!makeReady(session)) return@attempt
            if (attached.any { it is ImageContext } && !session.transcript.takesImages) {
                notices.show(Message(R.string.agent_takes_no_images))
                return@attempt
            }
            if (replaced != null) {
                agents.rewind(session.id, replaced.key)
                session.editing = null
            }
            agents.prompt(session.id, promptOf(text, attached, session.transcript.takesFiles))
            hasArrived = true
            refresh()
        }.also { job ->
            // A job that is cancelled before it runs never reaches a finally block.
            job.invokeOnCompletion {
                session.isSending = false
                session.pending = null
                onEnd(hasArrived)
            }
        }
    }

    private suspend fun saveAll(): Boolean {
        for (file in editors.open.filter { it.isDirty }) {
            if (file.conflict == null && editors.save(file)) continue
            if (file.conflict != null) {
                notices.show(Message(R.string.solve_conflict_first, HostText.display(file.path.name)))
            }
            return false
        }
        return true
    }

    /** Waits until the agent takes a prompt. False when it does not come up, which the transcript explains. */
    private suspend fun makeReady(session: AgentSession): Boolean {
        session.isWaking = true
        try {
            if (session.isBuiltIn) renewKeys(sessions.any { it.isBuiltIn && it.isRunning })
            return wake(session)
        } finally {
            session.isWaking = false
        }
    }

    private suspend fun wake(session: AgentSession): Boolean {
        val transcript = session.transcript
        follow(session)
        settle(session, since = if (session.isLoaded) -1 else session.changes.value)
        val needsKeys = session.isBuiltIn && hasOldKeys
        if (transcript.state == AgentState.Ready && !needsKeys) return true
        if (session.following?.isActive != true) return false
        if (transcript.state == AgentState.Ready) {
            val before = session.changes.value
            agents.stop(session.id)
            settle(session, before)
        }
        val before = session.changes.value
        try {
            launchAgent(session)
        } catch (error: HostException) {
            if (error.code != "conflict") throw error
        }
        settle(session, before)
        return transcript.state == AgentState.Ready
    }

    /** The built-in agent forgets its keys when it ends, so it gets them with every start. */
    private suspend fun launchAgent(session: AgentSession) {
        val keys = if (session.isBuiltIn) secret() else null
        when {
            keys != null -> agents.authenticate(session.id, KEY_METHOD, keys)
            // Takes the deleted keys from an agent that still runs.
            session.isBuiltIn && hasOldKeys -> agents.authenticate(session.id, KEY_METHOD, secretOf(emptyList()))
            else -> agents.resume(session.id)
        }
        if (session.isBuiltIn) hasOldKeys = false
    }

    /** The next message starts the agent with the new keys. */
    fun onKeysRenewed() {
        hasOldKeys = true
    }

    /** The user changed the keys of the built-in agent. */
    fun onKeysChanged() {
        hasOldKeys = true
        val session = active
        if (session.isNew || !session.isBuiltIn || session.isRunning || session.isSending) return
        if (session.transcript.state == AgentState.Stopped) return
        attempt(R.string.could_not_start_agent) { makeReady(session) }
    }

    private suspend fun settle(session: AgentSession, since: Int) {
        session.changes.first { count ->
            session.following?.isActive != true ||
                count > since && session.transcript.state != AgentState.Starting
        }
    }

    /** Ends the turn, or gives up sending while the agent is still starting. The draft stays in that case. */
    fun cancel(session: AgentSession) {
        if (session.isRunning) {
            attempt(R.string.could_not_stop_agent) { agents.cancel(session.id) }
        } else {
            session.sending?.cancel()
        }
    }

    fun choose(session: AgentSession, permission: Permission, option: PermissionOption) {
        val outcome = JSONObject().put("outcome", "selected").put("optionId", option.id)
        answer(session, permission.key, JSONObject().put("outcome", outcome))
    }

    /** [content] is null when the user declines. */
    fun reply(session: AgentSession, question: Question, content: JSONObject?) {
        val result = JSONObject().put("action", if (content == null) "decline" else "accept")
        answer(session, question.key, result.putOpt("content", content))
    }

    private fun answer(session: AgentSession, request: Long, result: JSONObject) {
        if (session.answering != null) return
        session.answering = request
        attempt(R.string.could_not_answer) {
            try {
                agents.answer(session.id, request, result)
            } catch (error: HostException) {
                // Withdrawn, or answered just now. The transcript shows which.
                if (error.code != "not_found") throw error
            } finally {
                session.answering = null
            }
        }
    }

    fun setOption(session: AgentSession, option: String, value: Any) {
        attempt(R.string.could_not_change_option) { agents.setOption(session.id, option, value) }
    }

    fun resume(session: AgentSession) {
        follow(session)
        attempt(R.string.could_not_start_agent) { launchAgent(session) }
    }

    fun signIn(session: AgentSession, method: SignIn) {
        val args = method.args
        if (args == null) {
            attempt(R.string.could_not_sign_in) { agents.authenticate(session.id, method.id) }
        } else {
            runInTerminal((session.entry.command + args).joinToString(" ", transform = ::quote))
        }
    }

    /** Signing in and installing happen where the user can see and answer what the program asks. */
    fun runInTerminal(line: String) {
        isOpen = false
        openTerminal(line)
    }

    /** The place of a file that a list of changes names. */
    fun pathOf(path: String) = root.child(path)

    suspend fun original(session: AgentSession, turn: Long, path: String) = agents.original(session.id, turn, path)

    fun keep(session: AgentSession, turn: Long, path: String) {
        session.decisions[turn to path] = Decision.Kept
    }

    /** Files that changed again after the turn are left alone, also when that is only unsaved text. */
    fun revert(session: AgentSession, turn: Long, changed: List<ChangedFile>) {
        attempt(R.string.could_not_revert) {
            val (unsaved, ready) = changed.partition { file ->
                editors.open.any { it.path == pathOf(file.path) && it.isDirty }
            }
            val created = ready.filter { it.kind == ChangeKind.Created }.map { pathOf(it.path) }.toSet()
            val result = editors.whileIdle(ready.map { pathOf(it.path) }) {
                val paths = ready.map { it.path }
                val result = if (paths.isEmpty()) null else agents.revert(session.id, root, turn, paths)
                result?.files?.forEach { if (it.path in created) editors.onDeleted(it.path) }
                result
            }
            editors.check(null)
            val files = result?.files.orEmpty()
            val paths = files.map { it.path }.toSet()
            val keys = ready.filter { pathOf(it.path) in paths }.map { turn to it.path }
            for (key in keys) session.decisions[key] = Decision.Reverted
            val failed = result?.failed.orEmpty()
            val left = unsaved.size + failed.size
            val other = failed.firstOrNull { it.code != "conflict" }
            val message = when {
                files.isEmpty() && other != null -> Message(R.string.could_not_revert, explain(other))
                files.isEmpty() -> Message(R.string.not_reverted)
                left > 0 -> Message(R.string.reverted_some, files.size, left)
                files.size == 1 -> Message(R.string.reverted_one, HostText.display(files.single().path.name))
                else -> Message(R.string.reverted_many, files.size)
            }
            if (files.isEmpty()) return@attempt notices.show(message)
            notices.show(
                message,
                NoticeAction(R.string.undo) {
                    attempt(R.string.could_not_undo) {
                        putBack(this.files, editors, files)
                        for (key in keys) session.decisions -= key
                        editors.check(null)
                    }
                },
            )
        }
    }

    /** Ends the agent of this session. The transcript stays. */
    fun stop(session: AgentSession) {
        attempt(R.string.could_not_stop_agent) { agents.stop(session.id) }
    }

    fun delete(session: AgentSession) {
        attempt(R.string.could_not_delete_session) {
            turns.withLock { agents.delete(session.id) }
            remove(session)
        }
    }

    private fun remove(session: AgentSession) {
        session.sending?.cancel()
        sessions -= session
        replace(session)
        session.following?.cancel()
    }

    private fun follow(session: AgentSession) {
        if (session.following?.isActive == true) return
        val job = scope.launch {
            try {
                while (attach(session) != AgentEnd.Closed) Unit
                remove(session)
            } catch (error: HostException) {
                when (error.code) {
                    "not_found" -> remove(session)
                    // Followed again after the next connection.
                    "disconnected" -> Unit
                    else -> notices.show(Message(R.string.could_not_follow_agent, explain(error)))
                }
            }
        }
        session.following = job
        job.invokeOnCompletion { session.changes.update { it + 1 } }
    }

    private suspend fun attach(session: AgentSession): AgentEnd = coroutineScope {
        val arrived = ConcurrentLinkedQueue<JSONObject>()
        val signal = Channel<Unit>(Channel.CONFLATED)
        val showing = launch {
            for (unused in signal) {
                take(session, arrived)
                delay(BATCH_MS)
            }
        }
        try {
            agents.attach(session.id, session.transcript.last) { event ->
                arrived += event
                signal.trySend(Unit)
            }
        } finally {
            showing.cancel()
            take(session, arrived)
        }
    }

    private fun take(session: AgentSession, arrived: ConcurrentLinkedQueue<JSONObject>) {
        val events = buildList<JSONObject> { while (true) add(arrived.poll() ?: break) }
        if (events.isEmpty()) return
        val wasRunning = session.transcript.isRunning
        session.transcript.apply(events)
        session.changes.value += events.count { it.optString("kind") == "state" }
        followSteps(session)
        if (events.any { it.optString("kind") == "terminal" }) onTerminals()
        if (wasRunning && !session.transcript.isRunning) {
            // The agent may have been started before the keys were renewed.
            val end = session.transcript.items.lastOrNull() as? TurnEnd
            if (session.isBuiltIn && end?.reason == "auth_required") hasOldKeys = true
            editors.check(null)
            refresh()
        }
    }

    /** Starts each step once, and ends those that the agent no longer waits for. */
    private fun followSteps(session: AgentSession) {
        val steps = session.transcript.steps
        for (place in browsing.keys.filter { (id, key) -> id == session.id && steps.none { it.key == key } }) {
            browsing.remove(place)?.cancel()
        }
        for (step in steps) {
            val place = session.id to step.key
            // The agent has given up on an old one, for example after the app was closed.
            if (place in browsing || System.currentTimeMillis() - step.at > STEP_MS) continue
            browsing[place] = scope.launch {
                val result = browse(step.params)
                try {
                    agents.answer(session.id, step.key, result)
                } catch (_: HostException) {
                    // Withdrawn, or the connection is lost. The agent goes on without an answer.
                }
            }
        }
    }

    private fun attempt(@StringRes failed: Int, work: suspend () -> Unit): Job = scope.launch {
        try {
            work()
        } catch (error: HostException) {
            notices.show(Message(failed, explain(error)))
        }
    }

    private fun explain(error: HostException) = if (error.code == "agent_failed") {
        Message(R.string.agent_says, error.message.orEmpty())
    } else {
        Message.reason(error)
    }

    private companion object {
        /** Text arrives in many small pieces, so they are shown together. */
        const val BATCH_MS = 50L

        /** How long an agent waits for a step in the browser. */
        const val STEP_MS = 60_000L
    }
}
