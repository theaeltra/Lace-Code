package io.github.theaeltra.lacecode.host

import android.content.Context
import android.os.Build
import io.github.theaeltra.lacecode.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The connection to the host on a server. The `ssh` program in Termux carries it, so [phone] has to be connected as
 * long as this is.
 */
class ServerClient(
    private val context: Context,
    private val phone: HostClient,
    /** A name from the SSH configuration, or `user@server:port`. */
    val server: String,
) : HostClient() {
    private var run: Job? = null
    private var answers = Channel<ByteArray>(Channel.UNLIMITED)

    /** What was answered last, to notice that it was wrong. */
    private var answered: ServerQuestion? = null
    private var wasAsked = false
    private var hasDeclined = false

    override var working: Boolean
        get() = super.working
        set(value) {
            super.working = value
            phone.working = value
        }

    init {
        log("Lace Code ${BuildConfig.VERSION_NAME}, Android ${Build.VERSION.RELEASE}, ${Build.MODEL}")
        scope.launch {
            phone.state.collect { state ->
                mutableState.update { it.copy(termux = state.termux, permission = state.permission) }
                val own = this@ServerClient.state.value.connection
                val isPhoneBack = own == Connection.Failed(Problem.NoTermux) && state.connection is Connection.Connected
                if (own == Connection.Idle || isPhoneBack) connect()
            }
        }
    }

    override fun refresh() {
        val connection = state.value.connection
        if (connection is Connection.Failed && !isPointless(connection.problem)) connect()
    }

    override fun isPointless(problem: Problem): Boolean = when (problem) {
        Problem.SshMissing,
        Problem.ServerNameOdd,
        Problem.ServerWithoutBash,
        Problem.ServerUnsupported,
        Problem.Declined,
        -> true
        // It would ask for the password again and again.
        Problem.ServerRefused -> wasAsked
        else -> super.isPointless(problem)
    }

    override suspend fun prepare(): HostConnection {
        stopRun()
        mutableState.update { it.copy(words = "") }
        if (phone.state.value.connection !is Connection.Connected) phone.connect()
        val ready = phone.state.first { it.connection != Connection.Connecting }
        if (ready.connection !is Connection.Connected) throw StartException(Problem.NoTermux)
        return HostConnection.startForServer(BuildConfig.VERSION_NAME, START_TIMEOUT_MS) { processor ->
            context.assets.open("host/lace-host-$processor").use { it.readBytes() }
        }
    }

    override fun launchHost(host: HostConnection) {
        val outcome = outcome
        val answers = Channel<ByteArray>(Channel.UNLIMITED)
        this.answers = answers
        answered = null
        wasAsked = false
        hasDeclined = false
        run = scope.launch {
            val problem = try {
                val end = phone.ssh.run(server, host.port, host.script(), answers) { report ->
                    scope.launch { if (this@ServerClient.answers === answers) onReport(report) }
                }
                log("ssh ended with code ${end.code}")
                if (end.words.isNotBlank()) log(end.words)
                if (!outcome.isCompleted) mutableState.update { it.copy(words = end.words.trim()) }
                if (end.code == 0) {
                    // The host said that it is connected. The app may only not have noticed yet.
                    delay(NOTICE_MS)
                    Problem.HostDidNotConnect
                } else if (hasDeclined) {
                    Problem.Declined
                } else {
                    Problem.of(end)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: HostException) {
                log("ssh failed: ${e.code}: ${e.message}")
                when (e.code) {
                    "tool_missing" -> Problem.SshMissing
                    "not_found" -> Problem.ServerNameOdd
                    "disconnected" -> Problem.NoTermux
                    else -> Problem.Internal
                }
            }
            outcome.complete(Outcome.Failed(problem))
        }
    }

    /** A null [text] means that the user does not want to answer. */
    fun answer(question: ServerQuestion, text: String?) {
        if (state.value.question != question) return
        mutableState.update { it.copy(question = null) }
        answered = question
        hasDeclined = text == null
        answers.trySend(sshAnswer(question.id, text))
    }

    private fun onReport(report: SshReport) {
        when (report) {
            is SshReport.Question -> {
                wasAsked = true
                val question = ServerQuestion(
                    id = report.id,
                    text = report.text,
                    isConfirmation = report.isConfirmation,
                    isRepeated = !report.isConfirmation && answered?.text == report.text,
                )
                mutableState.update { it.copy(question = question) }
            }
            SshReport.Started -> {
                log("Logged in")
                mutableState.update { it.copy(question = null) }
            }
        }
    }

    override fun onOver() = stopRun()

    private fun stopRun() {
        run?.cancel()
        run = null
        mutableState.update { it.copy(question = null) }
    }

    override fun close() {
        working = false
        super.close()
    }

    private companion object {
        /** The user may have to look for a password first. */
        const val START_TIMEOUT_MS = 600_000L
        const val NOTICE_MS = 5_000L
    }
}
