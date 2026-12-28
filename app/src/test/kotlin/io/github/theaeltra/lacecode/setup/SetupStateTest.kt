package io.github.theaeltra.lacecode.setup

import io.github.theaeltra.lacecode.host.Connection
import io.github.theaeltra.lacecode.host.HostState
import io.github.theaeltra.lacecode.host.PermissionStatus
import io.github.theaeltra.lacecode.host.Problem
import io.github.theaeltra.lacecode.host.TermuxResult
import io.github.theaeltra.lacecode.host.TermuxStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SetupStateTest {
    private val ready = HostState(TermuxStatus.Installed, PermissionStatus.Granted)

    private fun HostState.current() = steps().filterValues { it == StepStatus.Current }.keys.single()

    private fun result(exitCode: Int?, error: String = "") = TermuxResult(1, exitCode, error, stderr = "")

    @Test
    fun showsTheFirstMissingStep() {
        assertEquals(Step.Termux, HostState().current())
        assertEquals(Step.Termux, HostState(TermuxStatus.TooOld, PermissionStatus.Granted).current())
        assertEquals(Step.Permission, HostState(TermuxStatus.Installed).current())
        assertEquals(Step.Connect, ready.current())
    }

    @Test
    fun asksForTheSettingOnlyWhenTermuxRefused() {
        val refused = ready.copy(connection = Connection.Failed(Problem.ExternalAppsOff))
        assertEquals(Step.ExternalApps, refused.current())

        val silent = ready.copy(connection = Connection.Failed(Problem.NothingArrived))
        assertEquals(Step.Connect, silent.current())
        assertEquals(StepStatus.Waiting, silent.steps()[Step.ExternalApps])

        val full = ready.copy(connection = Connection.Failed(Problem.CannotWrite))
        assertEquals(StepStatus.Done, full.steps()[Step.ExternalApps])
    }

    @Test
    fun namesTheProblemFromTermux() {
        val policy = "RunCommandService requires `allow-external-apps` property to be set to `true`"
        assertEquals(Problem.ExternalAppsOff, Problem.of(result(null, policy)))
        assertEquals(
            Problem.TermuxNotReady,
            Problem.of(result(null, "executable not found at \"/data/data/com.termux/files/usr/bin/bash\"")),
        )
        assertEquals(Problem.CannotReachApp, Problem.of(result(20)))
        assertEquals(Problem.DownloadDamaged, Problem.of(result(21)))
        assertEquals(Problem.CannotWrite, Problem.of(result(22)))
        assertEquals(Problem.ScriptFailed, Problem.of(result(1)))
        assertNull(Problem.of(result(0)))
    }
}
