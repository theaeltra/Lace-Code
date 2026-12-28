package io.github.theaeltra.lacecode.setup

import android.app.Application
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.theaeltra.lacecode.BuildConfig
import io.github.theaeltra.lacecode.host.FolderListing
import io.github.theaeltra.lacecode.host.HostConnection
import io.github.theaeltra.lacecode.host.HostEvent
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostMessages
import io.github.theaeltra.lacecode.host.Termux
import io.github.theaeltra.lacecode.host.TermuxResult
import io.github.theaeltra.lacecode.host.TermuxResults
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject

class SetupViewModel(application: Application) : AndroidViewModel(application) {
    private sealed interface Outcome {
        data class Connected(val event: HostEvent.Connected) : Outcome

        data class Failed(val problem: Problem) : Outcome
    }

    private val termux = Termux(application)
    private val mutableState = MutableStateFlow(SetupState())
    val state: StateFlow<SetupState> = mutableState.asStateFlow()

    private var connection: HostConnection? = null
    private var attempt: Job? = null
    private var launchId = SystemClock.elapsedRealtime().toInt()
    private var outcome = CompletableDeferred<Outcome>()

    init {
        log("Lace Code ${BuildConfig.VERSION_NAME}, Android ${Build.VERSION.RELEASE}, ${Build.MODEL}")
        viewModelScope.launch { TermuxResults.flow.collect { onTermuxResult(it) } }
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
        attempt = viewModelScope.launch {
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
            }
            mutableState.update { it.copy(connection = result) }
        }
    }

    override fun onCleared() {
        connection?.close()
    }

    private suspend fun start(): Connection {
        connection?.close()
        val outcome = CompletableDeferred<Outcome>()
        this.outcome = outcome
        val id = ++launchId
        val assets = getApplication<Application>().assets
        val host = HostConnection.start(BuildConfig.VERSION_NAME, START_TIMEOUT_MS) {
            assets.open("host/lace-host").use { it.readBytes() }
        }
        connection = host
        host.readEvents(viewModelScope) { event ->
            when (event) {
                is HostEvent.Connected -> outcome.complete(Outcome.Connected(event))
                is HostEvent.Failed -> outcome.complete(Outcome.Failed(Problem.of(event.reason)))
                else -> viewModelScope.launch { onClosed(host) }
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

        val info = HostMessages.info(host.request("host.info"))
        log("Host ${info.version}, process ${info.pid}")
        info.outdated?.let { log("An older host is busy: $it") }
        val roundTrip = measureRoundTrip(host)
        log("Round trip: $roundTrip µs")
        val listStart = SystemClock.elapsedRealtime()
        val folder = listProjects(host)
        val listMs = SystemClock.elapsedRealtime() - listStart
        log("Listed ${folder.entries.size} entries in $listMs ms")
        return Connection.Connected(
            info,
            folder,
            Measurements(connectMs, event.installedMs, roundTrip, listMs),
        )
    }

    private suspend fun measureRoundTrip(host: HostConnection): Long {
        val times = List(PINGS) {
            val start = System.nanoTime()
            host.request("host.ping")
            System.nanoTime() - start
        }
        return times.sorted()[PINGS / 2] / 1_000
    }

    private suspend fun listProjects(host: HostConnection): FolderListing {
        suspend fun list(path: String) =
            HostMessages.listing(host.request("fs.list", JSONObject().put("path", path)))
        return try {
            list("~/projects")
        } catch (e: HostException) {
            if (e.code != "not_found") throw e
            list("~")
        }
    }

    private fun onTermuxResult(result: TermuxResult) {
        log("Termux: exit code ${result.exitCode}")
        listOf(result.error, result.stderr).filter { it.isNotBlank() }.forEach { log(it.trim().take(2_000)) }
        if (result.launchId != launchId) return
        Problem.of(result)?.let { outcome.complete(Outcome.Failed(it)) }
    }

    private suspend fun onClosed(host: HostConnection) {
        // An attempt that is still running reports the loss itself, unless it was just finishing.
        attempt?.join()
        if (connection !== host) return
        log("The connection ended")
        connection = null
        mutableState.update { it.copy(connection = Connection.Failed(Problem.Disconnected)) }
    }

    private fun log(message: String) {
        val time = LocalTime.now().format(LOG_TIME)
        mutableState.update { it.copy(log = (it.log + "$time  $message").takeLast(LOG_LINES)) }
    }

    private companion object {
        const val START_TIMEOUT_MS = 30_000L
        const val PINGS = 21
        const val LOG_LINES = 300
        val LOG_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    }
}
