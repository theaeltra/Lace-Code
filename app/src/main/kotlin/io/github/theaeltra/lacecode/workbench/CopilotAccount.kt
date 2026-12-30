package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.COPILOT
import io.github.theaeltra.lacecode.agent.DeviceCode
import io.github.theaeltra.lacecode.agent.GitHub
import io.github.theaeltra.lacecode.agent.ModelService
import io.github.theaeltra.lacecode.agent.TokenAnswer
import io.github.theaeltra.lacecode.host.CopilotEngine
import io.github.theaeltra.lacecode.host.HostCopilot
import io.github.theaeltra.lacecode.host.HostException
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * GitHub Copilot for the built-in agent: GitHub's program in Termux, and the user's sign-in.
 *
 * Only for the main thread. The work goes on when its dialog is closed.
 */
internal class CopilotAccount(
    private val scope: CoroutineScope,
    private val services: ModelServices,
    private val github: GitHub,
    private val host: HostCopilot,
    private val io: CoroutineContext,
    /** The agent can use the sign-in from now on. */
    private val onInstalled: () -> Unit,
    /** An agent that already runs still has the old token, which no longer works. */
    private val onRenewed: () -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Null until Termux told it. */
    var engine by mutableStateOf<CopilotEngine?>(null)
        private set

    /** How much of the download has arrived, from 0 to 1. */
    var progress by mutableStateOf<Float?>(null)
        private set

    /** What the user has to enter at GitHub now. */
    var code by mutableStateOf<DeviceCode?>(null)
        private set
    var trouble by mutableStateOf<Message?>(null)
        private set
    var isBusy by mutableStateOf(false)
        private set

    /** The stored sign-in. */
    val account: ModelService? get() = services.all.firstOrNull { it.id == COPILOT.id }

    /** GitHub no longer accepts the sign-in, so the user has to do it again. */
    val hasEnded: Boolean
        get() = account?.let { it.refresh == null && it.expires != null && it.expires <= now() } == true

    private var work: Job? = null
    private var renewal: Job? = null

    private fun start(task: suspend () -> Unit) {
        if (isBusy) return
        isBusy = true
        trouble = null
        work = scope.launch {
            try {
                task()
            } catch (error: HostException) {
                trouble = when (error.code) {
                    "agent_failed", "conflict" -> Message(R.string.copilot_failed, error.message.orEmpty())
                    else -> Message.reason(error)
                }
            } catch (_: IOException) {
                trouble = Message(R.string.github_unreachable)
            } finally {
                progress = null
                code = null
                isBusy = false
            }
        }
    }

    fun check() = start { engine = host.state() }

    fun install() = start {
        progress = 0f
        engine = host.install { done, total -> if (total > 0) progress = done.toFloat() / total }
        if (account != null) onInstalled()
    }

    /** Stops the download, or the waiting for the user. */
    fun cancel() {
        work?.cancel()
    }

    fun signIn() = start {
        val given = withContext(io) { github.code() }
        code = given
        val end = now() + given.lasts
        var pause = given.pause
        while (now() < end) {
            delay(pause)
            val answer = try {
                withContext(io) { github.tokens(given.device) }
            } catch (_: IOException) {
                // The phone may cut off apps in the background while the user is in the browser.
                continue
            }
            when (answer) {
                TokenAnswer.Waiting -> Unit
                TokenAnswer.TooFast -> pause += SLOWER_MS
                is TokenAnswer.Tokens -> return@start keep(answer)
                is TokenAnswer.Refused -> {
                    trouble = when (answer.reason) {
                        "access_denied" -> Message(R.string.sign_in_declined)
                        "expired_token" -> Message(R.string.sign_in_too_late)
                        else -> Message(R.string.copilot_failed, answer.reason)
                    }
                    return@start
                }
            }
        }
        trouble = Message(R.string.sign_in_too_late)
    }

    private suspend fun keep(tokens: TokenAnswer.Tokens) {
        val name = try {
            withContext(io) { github.account(tokens.access) }
        } catch (_: IOException) {
            null
        }
        if (!services.save(COPILOT.copy(account = name).with(tokens))) trouble = Message(R.string.could_not_store_key)
    }

    fun signOut() = start {
        if (!services.remove(COPILOT.id)) trouble = Message(R.string.could_not_store_key)
    }

    /** Takes the program away, and the sign-in with it. */
    fun remove() = start {
        engine = host.remove()
        if (account != null && !services.remove(COPILOT.id)) trouble = Message(R.string.could_not_store_key)
    }

    /**
     * Gets the next token before the present one ends. A running turn needs the present one, which
     * GitHub ends at once. Without a connection everything stays as it is.
     */
    suspend fun renew(isRunning: Boolean) {
        services.load()
        val service = account ?: return
        val refresh = service.refresh ?: return
        val expires = service.expires ?: return
        if (isRunning || expires - now() > EARLY_MS) return
        // Not a child of the caller: a token that is lost on its way cannot be asked for again.
        val job = renewal?.takeIf { it.isActive } ?: scope.launch { exchange(service, refresh) }.also { renewal = it }
        job.join()
    }

    private suspend fun exchange(service: ModelService, refresh: String) {
        val answer = try {
            withContext(io) { github.renewed(refresh) }
        } catch (_: IOException) {
            return
        }
        // The user signed out or in again in the meantime.
        if (account != service) return
        when (answer) {
            is TokenAnswer.Tokens -> if (services.save(service.with(answer), isQuiet = true)) onRenewed()
            is TokenAnswer.Refused ->
                if (answer.reason in ENDED) services.save(service.copy(refresh = null), isQuiet = true)
            else -> Unit
        }
    }

    private fun ModelService.with(tokens: TokenAnswer.Tokens) =
        copy(key = tokens.access, refresh = tokens.refresh, expires = tokens.lasts?.let { now() + it })

    private companion object {
        const val SLOWER_MS = 5_000L

        /** The second one is the answer to a sign-in with an app that Lace Code no longer uses. */
        val ENDED = setOf("bad_refresh_token", "incorrect_client_credentials")

        /** A token lasts eight hours. */
        const val EARLY_MS = 4 * 60 * 60 * 1000L
    }
}
