package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.COPILOT
import io.github.theaeltra.lacecode.agent.DeviceCode
import io.github.theaeltra.lacecode.agent.GitHub
import io.github.theaeltra.lacecode.agent.TokenAnswer
import io.github.theaeltra.lacecode.host.CopilotEngine
import io.github.theaeltra.lacecode.host.HostCopilot
import io.github.theaeltra.lacecode.host.HostException
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val HOUR = 60 * 60 * 1000L

private fun tokens(name: String) = TokenAnswer.Tokens("ghu-$name", "ghr-$name", 8 * HOUR)

/** Gives the prepared answers one after another. Null stands for a lost connection. */
private class FakeGitHub : GitHub {
    val answers = ConcurrentLinkedQueue<() -> TokenAnswer>()
    val asked = ConcurrentLinkedQueue<String>()
    var pause = 1L
    var lasts = 60_000L

    fun answer(vararg given: TokenAnswer?) = given.forEach { answers += { it ?: throw IOException("offline") } }

    override fun code() = DeviceCode("AB12-CD34", "https://github.com/login/device", "device", pause, lasts)

    private fun next(question: String): TokenAnswer {
        asked += question
        return answers.poll()?.invoke() ?: TokenAnswer.Waiting
    }

    override fun tokens(device: String) = next(device)

    override fun renewed(refresh: String) = next(refresh)

    override fun account(access: String) = "me"
}

private class FakeEngine : HostCopilot {
    var isInstalled = false
    var failure: HostException? = null

    /** The download waits for it. */
    val arrived = CompletableDeferred<Unit>()

    override suspend fun state(): CopilotEngine {
        failure?.let { throw it }
        return CopilotEngine(isSupported = true, isInstalled = isInstalled, download = 100)
    }

    override suspend fun install(onProgress: (Long, Long) -> Unit): CopilotEngine {
        onProgress(25, 100)
        arrived.await()
        failure?.let { throw it }
        isInstalled = true
        return state()
    }

    override suspend fun remove(): CopilotEngine {
        isInstalled = false
        return state()
    }
}

class CopilotAccountTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val github = FakeGitHub()
    private val engine = FakeEngine()
    private var time = 1_000_000L
    private var changes = 0
    private var installed = 0
    private var renewed = 0

    private class Setup(val scope: CoroutineScope, val services: ModelServices, val copilot: CopilotAccount)

    private fun run(test: suspend Setup.() -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val services = ModelServices(scope, Dispatchers.IO, File(folder.root, "services"), FakeSeal(7)) { changes++ }
        val copilot = CopilotAccount(
            scope,
            services,
            github,
            engine,
            Dispatchers.IO,
            onInstalled = { installed++ },
            onRenewed = { renewed++ },
            now = { time },
        )
        try {
            Setup(scope, services, copilot).test()
        } finally {
            scope.cancel()
        }
    }

    private suspend fun Setup.signedIn() {
        github.answer(tokens("1"))
        copilot.signIn()
        until { !copilot.isBusy }
        github.asked.clear()
    }

    @Test
    fun theUserSignsInWithACode() = run {
        github.answer(TokenAnswer.Waiting, null, tokens("1"))
        github.pause = 20
        copilot.signIn()
        until { copilot.code != null }
        assertEquals("AB12-CD34", copilot.code?.code)
        until { !copilot.isBusy }
        assertNull(copilot.code)
        assertNull(copilot.trouble)
        val account = COPILOT.copy(key = "ghu-1", refresh = "ghr-1", expires = time + 8 * HOUR, account = "me")
        assertEquals(account, copilot.account)
        assertEquals(1, changes)
        assertEquals(3, github.asked.size)
        copilot.signOut()
        until { !copilot.isBusy }
        assertNull(copilot.account)
    }

    @Test
    fun aRefusedOrLateSignInIsExplained() = run {
        github.answer(TokenAnswer.Refused("access_denied"))
        copilot.signIn()
        until { !copilot.isBusy }
        assertEquals(Message(R.string.sign_in_declined), copilot.trouble)
        github.lasts = 0
        copilot.signIn()
        until { !copilot.isBusy }
        assertEquals(Message(R.string.sign_in_too_late), copilot.trouble)
        assertNull(copilot.account)
    }

    @Test
    fun waitingForTheUserCanBeStopped() = run {
        github.pause = 60_000
        copilot.signIn()
        until { copilot.code != null }
        copilot.cancel()
        until { !copilot.isBusy }
        assertNull(copilot.code)
        assertNull(copilot.trouble)
    }

    @Test
    fun theProgramIsInstalledAndRemoved() = run {
        copilot.check()
        until { copilot.engine != null && !copilot.isBusy }
        assertFalse(copilot.engine!!.isInstalled)
        signedIn()
        copilot.install()
        until { copilot.progress == 0.25f }
        engine.arrived.complete(Unit)
        until { !copilot.isBusy }
        assertTrue(copilot.engine!!.isInstalled)
        assertNull(copilot.progress)
        assertEquals(1, installed)
        copilot.remove()
        until { !copilot.isBusy }
        assertFalse(copilot.engine!!.isInstalled)
        assertNull(copilot.account)
    }

    @Test
    fun aFailedDownloadIsExplained() = run {
        engine.failure = HostException("agent_failed", "It arrived damaged.")
        engine.arrived.complete(Unit)
        copilot.install()
        until { !copilot.isBusy }
        assertEquals(Message(R.string.copilot_failed, "It arrived damaged."), copilot.trouble)
        assertNull(copilot.progress)
        assertEquals(0, installed)
    }

    @Test
    fun aTokenIsRenewedOnceBeforeItEnds() = run {
        signedIn()
        copilot.renew(isRunning = false)
        time += 5 * HOUR
        copilot.renew(isRunning = true)
        assertTrue(github.asked.isEmpty())
        github.answer(tokens("2"))
        val both = List(2) { scope.launch { copilot.renew(isRunning = false) } }
        both.forEach { it.join() }
        assertEquals(listOf("ghr-1"), github.asked.toList())
        assertEquals("ghu-2", copilot.account?.key)
        assertEquals("ghr-2", copilot.account?.refresh)
        assertEquals("me", copilot.account?.account)
        assertEquals(1, renewed)
        // A quiet change, because the caller hands the new token on by itself.
        assertEquals(1, changes)
    }

    @Test
    fun withoutAConnectionTheSignInStays() = run {
        signedIn()
        val before = copilot.account
        time += 5 * HOUR
        github.answer(null)
        copilot.renew(isRunning = false)
        assertEquals(before, copilot.account)
        github.answer(TokenAnswer.Refused("server_error"))
        copilot.renew(isRunning = false)
        assertEquals(before, copilot.account)
        assertEquals(0, renewed)
    }

    @Test
    fun aSignInThatGitHubEndedIsNoticed() = run {
        signedIn()
        time += 9 * HOUR
        assertFalse(copilot.hasEnded)
        github.answer(TokenAnswer.Refused("bad_refresh_token"))
        copilot.renew(isRunning = false)
        assertTrue(copilot.hasEnded)
        copilot.renew(isRunning = false)
        assertEquals(1, github.asked.size)
    }

    @Test
    fun aSignInWithAnEarlierAppHasEnded() = run {
        signedIn()
        time += 9 * HOUR
        github.answer(TokenAnswer.Refused("incorrect_client_credentials"))
        copilot.renew(isRunning = false)
        assertTrue(copilot.hasEnded)
    }

    @Test
    fun signingOutWinsOverARenewal() = run {
        signedIn()
        time += 5 * HOUR
        val isSignedOut = CountDownLatch(1)
        github.answers += {
            isSignedOut.await()
            tokens("2")
        }
        val renewal = scope.launch { copilot.renew(isRunning = false) }
        until { github.asked.isNotEmpty() }
        copilot.signOut()
        until { !copilot.isBusy }
        isSignedOut.countDown()
        renewal.join()
        assertNull(copilot.account)
        assertEquals(0, renewed)
    }
}
