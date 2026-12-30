package io.github.theaeltra.lacecode.host

enum class TermuxStatus { Missing, TooOld, Installed }

enum class PermissionStatus { NotGranted, Blocked, Granted }

/**
 * Why there is no connection. [termuxAccepted] is true when the script ran,
 * which proves that `allow-external-apps` is on.
 */
enum class Problem(val termuxAccepted: Boolean) {
    ExternalAppsOff(false),
    TermuxNotReady(true),
    StartRefused(false),
    NothingArrived(false),
    ScriptFailed(true),
    CannotReachApp(true),
    DownloadDamaged(true),
    CannotWrite(true),
    HostDidNotConnect(true),
    OtherProtocol(true),
    Disconnected(true),
    Internal(false),

    /** The rest is about a server. This one says that Termux itself is out of reach. */
    NoTermux(true),
    SshMissing(true),
    ServerNameOdd(true),
    ServerRefused(true),
    ServerWithoutBash(true),
    ServerUnsupported(true),
    Declined(true),
    ;

    companion object {
        /** Null if the script ended well, for example after handing over to a running host. */
        fun of(result: TermuxResult): Problem? = when {
            "allow-external-apps" in result.error -> ExternalAppsOff
            "bash" in result.error -> TermuxNotReady
            result.error.isNotBlank() -> ScriptFailed
            else -> when (result.exitCode) {
                null, 0 -> null
                20 -> CannotReachApp
                21 -> DownloadDamaged
                22 -> CannotWrite
                else -> ScriptFailed
            }
        }

        /** `ssh` ended before the host connected. */
        fun of(end: SshEnd): Problem = when {
            !end.isStarted -> ServerRefused
            else -> when (end.code) {
                20 -> CannotReachApp
                21 -> DownloadDamaged
                22 -> CannotWrite
                23 -> ServerUnsupported
                127 -> ServerWithoutBash
                255 -> ServerRefused
                else -> ScriptFailed
            }
        }

        /** From the `reason` of a failed session. */
        fun of(reason: String): Problem = when (reason) {
            "nothing_arrived" -> NothingArrived
            "host_did_not_connect" -> HostDidNotConnect
            "protocol" -> OtherProtocol
            else -> Internal
        }
    }
}

data class Measurements(
    val connectMs: Long,
    val installMs: Long?,
    val roundTripMicros: Long,
)

sealed interface Connection {
    data object Idle : Connection

    data object Connecting : Connection

    data class Failed(val problem: Problem) : Connection

    data class Connected(val info: HostInfo, val measurements: Measurements) : Connection
}

/** Something that `ssh` wants to know, for example a password. */
data class ServerQuestion(
    val id: Int,
    val text: String,
    /** The answer is yes or no. */
    val isConfirmation: Boolean,
    /** The same was asked just before, so that answer was not accepted. */
    val isRepeated: Boolean,
)

data class HostState(
    val termux: TermuxStatus = TermuxStatus.Missing,
    val permission: PermissionStatus = PermissionStatus.NotGranted,
    val connection: Connection = Connection.Idle,
    val log: List<String> = emptyList(),
    val question: ServerQuestion? = null,
    /** What `ssh` and the server printed when the last attempt failed. */
    val words: String = "",
) {
    val readyToConnect: Boolean
        get() = termux == TermuxStatus.Installed && permission == PermissionStatus.Granted
}
