package io.github.theaeltra.lacecode.host

import android.content.Context
import android.os.Build
import android.os.SystemClock
import io.github.theaeltra.lacecode.BuildConfig
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The connection to the host in Termux. */
class TermuxClient(private val context: Context) : HostClient() {
    private val termux = Termux(context)
    private var launchId = SystemClock.elapsedRealtime().toInt()

    init {
        log("Lace Code ${BuildConfig.VERSION_NAME}, Android ${Build.VERSION.RELEASE}, ${Build.MODEL}")
        scope.launch { TermuxResults.flow.collect { onTermuxResult(it) } }
    }

    /** Called on every resume, because the user comes back from Termux or Settings. */
    override fun refresh() {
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

    override suspend fun prepare(): HostConnection {
        // Answers to earlier starts say nothing about this one.
        ++launchId
        return HostConnection.start(BuildConfig.VERSION_NAME, START_TIMEOUT_MS) {
            context.assets.open("host/lace-host").use { it.readBytes() }
        }
    }

    override fun launchHost(host: HostConnection) {
        try {
            termux.runScript(host.script(), launchId)
        } catch (e: SecurityException) {
            log("Termux refused: ${e.message}")
            throw StartException(Problem.StartRefused)
        } catch (e: IllegalStateException) {
            log("Android refused: ${e.message}")
            throw StartException(Problem.StartRefused)
        }
    }

    private fun onTermuxResult(result: TermuxResult) {
        log("Termux: exit code ${result.exitCode}")
        listOf(result.error, result.stderr).filter { it.isNotBlank() }.forEach { log(it.trim().take(2_000)) }
        if (result.launchId != launchId) return
        Problem.of(result)?.let { outcome.complete(Outcome.Failed(it)) }
    }

    private companion object {
        const val START_TIMEOUT_MS = 30_000L
    }
}
