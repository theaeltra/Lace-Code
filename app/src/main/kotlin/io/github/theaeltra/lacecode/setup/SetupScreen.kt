package io.github.theaeltra.lacecode.setup

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.Connection
import io.github.theaeltra.lacecode.host.HostState
import io.github.theaeltra.lacecode.host.PermissionStatus
import io.github.theaeltra.lacecode.host.Problem
import io.github.theaeltra.lacecode.host.Termux
import io.github.theaeltra.lacecode.host.TermuxStatus
import io.github.theaeltra.lacecode.theme.LaceTheme

interface SetupActions {
    fun askPermission()

    fun openAppSettings()

    fun openLink(url: String)

    fun openTermux()

    fun copyAndOpenTermux()

    fun connect()

    fun copyLog()
}

private const val TERMUX_GITHUB = "https://github.com/termux/termux-app/releases"
private const val TERMUX_FDROID = "https://f-droid.org/packages/com.termux/"

@Composable
fun SetupScreen(
    state: HostState,
    actions: SetupActions,
    onTestEditor: () -> Unit,
    onBack: (() -> Unit)? = null,
) {
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(LaceTheme.colors["editor.background"])
            .padding(insets),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (onBack != null) item { SecondaryButton(R.string.back, onBack) }
        item {
            Text(
                text = stringResource(R.string.setup_title),
                modifier = Modifier
                    .padding(bottom = 8.dp)
                    .semantics { heading() },
                color = LaceTheme.colors["foreground"],
                fontSize = 22.sp,
            )
        }
        items(state.steps().toList(), key = { (step, _) -> step.name }) { (step, status) ->
            StepRow(step, status) { StepDetails(step, state, actions) }
        }
        item { SecondaryButton(R.string.test_editor, onTestEditor) }
        val connection = state.connection
        if (connection is Connection.Connected) {
            item { SectionHeader(stringResource(R.string.measurements)) }
            item { MeasurementsText(connection) }
        }
        item { SectionHeader(stringResource(R.string.log)) }
        item {
            FilledTonalButton(onClick = actions::copyLog, shape = MaterialTheme.shapes.small) {
                Text(stringResource(R.string.copy_log))
            }
        }
        item {
            SelectionContainer {
                Text(
                    text = state.log.joinToString("\n"),
                    color = LaceTheme.colors["descriptionForeground"],
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                )
            }
        }
    }
}

@Composable
private fun StepRow(step: Step, status: StepStatus, details: @Composable () -> Unit) {
    val (mark, color) = when (status) {
        StepStatus.Done -> "✓" to "testing.iconPassed"
        StepStatus.Current -> "●" to "focusBorder"
        StepStatus.Waiting -> "○" to "descriptionForeground"
    }
    val spoken = stringResource(
        when (status) {
            StepStatus.Done -> R.string.step_done
            StepStatus.Current -> R.string.step_current
            StepStatus.Waiting -> R.string.step_waiting
        },
    )
    Row(Modifier.fillMaxWidth()) {
        Text(
            text = mark,
            modifier = Modifier
                .width(28.dp)
                .clearAndSetSemantics { contentDescription = spoken },
            color = LaceTheme.colors[color],
            fontSize = 16.sp,
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(step.title),
                color = LaceTheme.colors[if (status == StepStatus.Waiting) "descriptionForeground" else "foreground"],
                fontSize = 14.sp,
                fontWeight = if (status == StepStatus.Current) FontWeight.Medium else FontWeight.Normal,
            )
            if (status == StepStatus.Current) details()
        }
    }
}

@Composable
private fun StepDetails(step: Step, state: HostState, actions: SetupActions) {
    when (step) {
        Step.Termux -> {
            Description(
                stringResource(
                    if (state.termux == TermuxStatus.TooOld) R.string.termux_too_old else R.string.termux_why,
                ),
            )
            Buttons {
                PrimaryButton(R.string.get_from_github) { actions.openLink(TERMUX_GITHUB) }
                SecondaryButton(R.string.get_from_fdroid) { actions.openLink(TERMUX_FDROID) }
            }
        }
        Step.Permission -> {
            Description(stringResource(R.string.permission_why))
            if (state.permission == PermissionStatus.Blocked) {
                ErrorText(stringResource(R.string.permission_blocked))
                Buttons { PrimaryButton(R.string.open_app_settings, actions::openAppSettings) }
            } else {
                Buttons { PrimaryButton(R.string.allow, actions::askPermission) }
            }
        }
        Step.ExternalApps -> {
            Description(stringResource(R.string.external_apps_why))
            Text(
                text = Termux.SETUP_COMMAND,
                modifier = Modifier
                    .background(LaceTheme.colors["sideBar.background"], MaterialTheme.shapes.small)
                    .padding(8.dp),
                color = LaceTheme.colors["foreground"],
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 16.sp,
            )
            Description(stringResource(R.string.external_apps_how))
            Buttons {
                PrimaryButton(R.string.copy_and_open_termux, actions::copyAndOpenTermux)
                SecondaryButton(R.string.check_again, actions::connect)
            }
        }
        Step.Connect -> ConnectDetails(state.connection, actions)
    }
}

@Composable
private fun ConnectDetails(connection: Connection, actions: SetupActions) {
    if (connection !is Connection.Failed) {
        Description(stringResource(R.string.connecting))
        return
    }
    ErrorText(stringResource(connection.problem.message))
    Buttons {
        PrimaryButton(R.string.try_again, actions::connect)
        if (connection.problem == Problem.TermuxNotReady || connection.problem == Problem.NothingArrived) {
            SecondaryButton(R.string.open_termux, actions::openTermux)
        }
    }
}

@Composable
private fun MeasurementsText(connection: Connection.Connected) {
    val measured = connection.measurements
    Column {
        BodyText(stringResource(R.string.host_version, connection.info.version))
        BodyText(stringResource(R.string.connect_time, measured.connectMs))
        BodyText(
            measured.installMs?.let { stringResource(R.string.install_time, it) }
                ?: stringResource(R.string.already_installed),
        )
        BodyText(stringResource(R.string.round_trip, measured.roundTripMicros))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Buttons(content: @Composable () -> Unit) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) { content() }
}

@Composable
private fun PrimaryButton(@StringRes label: Int, onClick: () -> Unit) {
    Button(onClick, Modifier.heightIn(min = 48.dp), shape = MaterialTheme.shapes.small) {
        Text(stringResource(label))
    }
}

@Composable
private fun SecondaryButton(@StringRes label: Int, onClick: () -> Unit) {
    FilledTonalButton(onClick, Modifier.heightIn(min = 48.dp), shape = MaterialTheme.shapes.small) {
        Text(stringResource(label))
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        modifier = Modifier
            .padding(top = 16.dp)
            .semantics { heading() },
        color = LaceTheme.colors["descriptionForeground"],
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
    )
}

@Composable
private fun BodyText(text: String) =
    Text(text, color = LaceTheme.colors["foreground"], fontSize = 14.sp)

@Composable
private fun Description(text: String) =
    Text(text, color = LaceTheme.colors["descriptionForeground"], fontSize = 14.sp)

@Composable
private fun ErrorText(text: String) =
    Text(text, color = LaceTheme.colors["errorForeground"], fontSize = 14.sp)

private val Step.title: Int
    @StringRes get() = when (this) {
        Step.Termux -> R.string.step_termux
        Step.Permission -> R.string.step_permission
        Step.ExternalApps -> R.string.step_external_apps
        Step.Connect -> R.string.step_connect
    }

private val Problem.message: Int
    @StringRes get() = when (this) {
        Problem.ExternalAppsOff -> R.string.external_apps_why
        Problem.TermuxNotReady -> R.string.problem_termux_not_ready
        Problem.StartRefused -> R.string.problem_start_refused
        Problem.NothingArrived -> R.string.problem_nothing_arrived
        Problem.ScriptFailed -> R.string.problem_script_failed
        Problem.CannotReachApp -> R.string.problem_cannot_reach_app
        Problem.DownloadDamaged -> R.string.problem_download_damaged
        Problem.CannotWrite -> R.string.problem_cannot_write
        Problem.HostDidNotConnect -> R.string.problem_host_did_not_connect
        Problem.OtherProtocol -> R.string.problem_other_protocol
        Problem.Disconnected -> R.string.problem_disconnected
        Problem.Internal,
        // Only a server has these, and ServerScreen explains them.
        Problem.NoTermux,
        Problem.SshMissing,
        Problem.ServerNameOdd,
        Problem.ServerRefused,
        Problem.ServerWithoutBash,
        Problem.ServerUnsupported,
        Problem.Declined,
        -> R.string.problem_internal
    }
