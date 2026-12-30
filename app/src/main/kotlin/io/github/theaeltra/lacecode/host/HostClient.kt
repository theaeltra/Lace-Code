package io.github.theaeltra.lacecode.host

import android.content.Context
import android.os.Build
import android.os.SystemClock
import io.github.theaeltra.lacecode.BuildConfig
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The connection to the host in Termux. Starts it, and gets it back after a
 * loss. Only for the main thread.
 */
class HostClient(private val context: Context) {
    private sealed interface Outcome {
        data class Connected(val event: HostEvent.Connected) : Outcome

        data class Failed(val problem: Problem) : Outcome
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val termux = Termux(context)
    private val mutableState = MutableStateFlow(HostState())
    val state: StateFlow<HostState> = mutableState.asStateFlow()

    private val mutableEvents = MutableSharedFlow<HostEvent.Host>(extraBufferCapacity = 64)
    val events: SharedFlow<HostEvent.Host> = mutableEvents.asSharedFlow()

    val files: HostFiles = RemoteFiles(::ready)

    internal val terminals: HostTerminals = RemoteTerminals(::ready)

    internal val search: HostSearch = RemoteSearch(::ready)
    internal val git: HostGit = RemoteGit(::ready)
    internal val agents: HostAgents = RemoteAgents(::ready)
    internal val languages: HostLanguages = RemoteLanguages(::ready)
    internal val plugins: HostPlugins = RemotePlugins(::ready)
    internal val copilot: HostCopilot = RemoteCopilot(::ready)
    internal val textSearch: HostTextSearch = RemoteTextSearch(::ready)

    private var connection: HostConnection? = null
    private var attempt: Job? = null
    private var retry: Job? = null
    private var failures = 0
    private var wasConnected = false
    private var launchId = SystemClock.elapsedRealtime().toInt()
    private var outcome = CompletableDeferred<Outcome>()

    /** A lost connection only comes back by itself while somebody is looking or an agent works. */
    var visible = false
        set(value) {
            field = value
            if (!isWanted) retry?.cancel()
        }

    /** Whether an agent is in the middle of something. */
    var working = false
        set(value) {
            field = value
            if (!isWanted) retry?.cancel()
        }

    private val isWanted get() = visible || working

    init {
        log("Lace Code ${BuildConfig.VERSION_NAME}, Android ${Build.VERSION.RELEASE}, ${Build.MODEL}")
        scope.launch { TermuxResults.flow.collect { onTermuxResult(it) } }
    }

    /** Called on every resume, because the user comes back from Termux or Settings. */
    fun refresh() {
        val version = termux.version()
        val status = when {
            version == null -> TermuxStatus.Missing
            Termux.isTooOld(version) -> TermuxStatus.TooOld
            else -> TermuxStatus.Installed
        }
        val granted = termux.mayRunCommands()
        val before = state.value
        mutableState.update {
            val permission = when {
                granted -> PermissionStatus.Granted
                it.permission == PermissionStatus.Granted -> PermissionStatus.NotGranted
                else -> it.permission
            }
            it.copy(termux = status, permission = permission)
        }
        if (before.termux != status) log("Termux: ${version ?: "not installed"}")
        if (before.permission != state.value.permission) log("Permission: ${state.value.permission}")
        if (state.value.connection !is Connection.Connected) connect()
    }

    fun onPermissionAnswer(granted: Boolean, mayAskAgain: Boolean) {
        val permission = when {
            granted -> PermissionStatus.Granted
            mayAskAgain -> PermissionStatus.NotGranted
            else -> PermissionStatus.Blocked
        }
        mutableState.update { it.copy(permission = permission) }
        log("Permission answer: $permission")
        connect()
    }

    fun connect() {
        if (!state.value.readyToConnect || attempt?.isActive == true) return
        retry?.cancel()
        attempt = scope.launch {
            mutableState.update { it.copy(connection = Connection.Connecting) }
            val result = try {
                start()
            } catch (e: CancellationException) {
                throw e
            } catch (e: HostException) {
                log("Request failed: ${e.code}: ${e.message}")
                Connection.Failed(if (e.code == "disconnected") Problem.Disconnected else Problem.Internal)
            } catch (e: Exception) {
                log("Failed: $e")
                Connection.Failed(Problem.Internal)
            }
            if (result is Connection.Failed) {
                log("No connection: ${result.problem}")
                connection?.close()
                connection = null
                failures++
            } else {
                failures = 0
                wasConnected = true
            }
            mutableState.update { it.copy(connection = result) }
            if (result is Connection.Failed) retryLater(result.problem)
        }
    }

    private fun retryLater(problem: Problem) {
        val pointless = problem == Problem.ExternalAppsOff || problem == Problem.StartRefused
        if (!wasConnected || !isWanted || pointless) return
        retry?.cancel()
        retry = scope.launch {
            delay(RETRY_DELAYS_MS[failures.coerceAtMost(RETRY_DELAYS_MS.lastIndex)])
            // connect() cancels this job, which must not stop the new attempt.
            retry = null
            connect()
        }
    }

    private suspend fun start(): Connection {
        connection?.close()
        val outcome = CompletableDeferred<Outcome>()
        this.outcome = outcome
        val id = ++launchId
        val host = HostConnection.start(BuildConfig.VERSION_NAME, START_TIMEOUT_MS) {
            context.assets.open("host/lace-host").use { it.readBytes() }
        }
        connection = host
        host.readEvents(scope) { event ->
            when (event) {
                is HostEvent.Connected -> outcome.complete(Outcome.Connected(event))
                is HostEvent.Failed -> outcome.complete(Outcome.Failed(Problem.of(event.reason)))
                is HostEvent.Host -> scope.launch { mutableEvents.emit(event) }
                else -> scope.launch { onClosed(host) }
            }
        }

        log("Starting the host")
        val sent = SystemClock.elapsedRealtime()
        try {
            termux.runScript(host.script(), id)
        } catch (e: SecurityException) {
            log("Termux refused: ${e.message}")
            return Connection.Failed(Problem.StartRefused)
        } catch (e: IllegalStateException) {
            log("Android refused: ${e.message}")
            return Connection.Failed(Problem.StartRefused)
        }
        val event = when (val result = outcome.await()) {
            is Outcome.Failed -> return Connection.Failed(result.problem)
            is Outcome.Connected -> result.event
        }
        val connectMs = SystemClock.elapsedRealtime() - sent
        log("Connected after $connectMs ms, " + (event.installedMs?.let { "installed after $it ms" } ?: "already installed"))

        val asked = System.nanoTime()
        val info = HostMessages.info(host.request("host.info"))
        val roundTrip = (System.nanoTime() - asked) / 1_000
        log("Host ${info.version}, process ${info.pid}, round trip $roundTrip µs")
        info.outdated?.let {
            log("An older host is busy: $it")
            return Connection.Failed(Problem.OtherProtocol)
        }
        return Connection.Connected(info, Measurements(connectMs, event.installedMs, roundTrip))
    }

    private fun onTermuxResult(result: TermuxResult) {
        log("Termux: exit code ${result.exitCode}")
        listOf(result.error, result.stderr).filter { it.isNotBlank() }.forEach { log(it.trim().take(2_000)) }
        if (result.launchId != launchId) return
        Problem.of(result)?.let { outcome.complete(Outcome.Failed(it)) }
    }

    /**
     * Ends a host that is older than the app, and its terminals and agents with it. The lost connection comes back
     * with the host that belongs to this app.
     */
    fun updateHost() {
        val host = ready() ?: return
        log("Ending the older host")
        scope.launch {
            try {
                host.request("host.shutdown")
            } catch (e: HostException) {
                if (e.code != "disconnected") log("The host did not end: ${e.code}: ${e.message}")
            }
        }
    }

    private fun ready(): HostConnection? = connection.takeIf { state.value.connection is Connection.Connected }

    private suspend fun onClosed(host: HostConnection) {
        // An attempt that is still running reports the loss itself, unless it was just finishing.
        attempt?.join()
        if (connection !== host) return
        log("The connection ended")
        connection = null
        mutableState.update { it.copy(connection = Connection.Failed(Problem.Disconnected)) }
        retryLater(Problem.Disconnected)
    }

    private fun log(message: String) {
        val time = LocalTime.now().format(LOG_TIME)
        mutableState.update { it.copy(log = (it.log + "$time  $message").takeLast(LOG_LINES)) }
    }

    private companion object {
        const val START_TIMEOUT_MS = 30_000L
        const val LOG_LINES = 300
        val LOG_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

        /** The first one is for a connection that worked until now. */
        val RETRY_DELAYS_MS = longArrayOf(0, 2_000, 5_000, 10_000, 30_000)
    }
}
