package io.github.theaeltra.lacecode.setup

import io.github.theaeltra.lacecode.host.Connection
import io.github.theaeltra.lacecode.host.HostState
import io.github.theaeltra.lacecode.host.Problem
import io.github.theaeltra.lacecode.host.TermuxStatus

enum class Step { Termux, Permission, ExternalApps, Connect }

enum class StepStatus { Done, Current, Waiting }

/** Exactly one step is current until everything is done. */
fun HostState.steps(): Map<Step, StepStatus> {
    val connection = connection
    val problem = (connection as? Connection.Failed)?.problem
    val done = mapOf(
        Step.Termux to (termux == TermuxStatus.Installed),
        Step.Permission to readyToConnect,
        Step.ExternalApps to
            (readyToConnect && (connection is Connection.Connected || problem?.termuxAccepted == true)),
        Step.Connect to (readyToConnect && connection is Connection.Connected),
    )
    val current = when {
        done.getValue(Step.Connect) -> null
        !done.getValue(Step.Termux) -> Step.Termux
        !done.getValue(Step.Permission) -> Step.Permission
        // Only an attempt can tell whether Termux accepts commands.
        problem == Problem.ExternalAppsOff -> Step.ExternalApps
        else -> Step.Connect
    }
    return done.mapValues { (step, isDone) ->
        when {
            step == current -> StepStatus.Current
            isDone -> StepStatus.Done
            else -> StepStatus.Waiting
        }
    }
}
