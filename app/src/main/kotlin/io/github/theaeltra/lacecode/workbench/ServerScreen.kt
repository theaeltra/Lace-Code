package io.github.theaeltra.lacecode.workbench

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.visible
import io.github.theaeltra.lacecode.agent.visibleProse
import io.github.theaeltra.lacecode.host.Connection
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.Problem
import io.github.theaeltra.lacecode.host.ServerClient
import io.github.theaeltra.lacecode.host.ServerQuestion
import io.github.theaeltra.lacecode.host.SshHosts
import io.github.theaeltra.lacecode.theme.LaceTheme

/** The connection to a server: what happens, what went wrong, and the way back to the phone. */
@Composable
internal fun ServerScreen(workbench: Workbench, onCopyLog: () -> Unit, onBack: (() -> Unit)?) {
    val colors = LaceTheme.colors
    val state = workbench.hostState
    val connection = state.connection
    val name = visibleProse(workbench.server.orEmpty())
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    LazyColumn(
        modifier = Modifier.fillMaxSize().background(colors["editor.background"]).padding(insets),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Text(
                text = stringResource(R.string.ssh_title, name),
                modifier = Modifier.padding(bottom = 8.dp).semantics { heading() },
                color = colors["foreground"],
                fontSize = 22.sp,
            )
        }
        item {
            Text(
                text = when (connection) {
                    Connection.Idle, Connection.Connecting -> stringResource(R.string.ssh_connecting, name)
                    is Connection.Connected -> stringResource(R.string.ssh_connected, name)
                    is Connection.Failed -> stringResource(connection.problem.serverMessage)
                },
                color = colors[if (connection is Connection.Failed) "errorForeground" else "foreground"],
                fontSize = 14.sp,
            )
        }
        if (connection is Connection.Failed && state.words.isNotBlank()) {
            item { Words(visible(state.words), 12) }
        }
        item {
            Column(modifier = Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (connection is Connection.Failed) {
                    PanelButton(R.string.try_again) { workbench.host.connect() }
                }
                if (onBack != null) PanelButton(R.string.back, onClick = onBack)
                PanelButton(R.string.back_to_phone) { workbench.servers.switchTo(null) }
            }
        }
        if (state.log.isNotEmpty()) {
            item { Words(state.log.joinToString("\n"), 11) }
            item { TextAction(R.string.copy_log, onClick = onCopyLog) }
        }
    }
}

@Composable
private fun Words(text: String, size: Int) {
    SelectionContainer {
        Text(
            text = text,
            color = LaceTheme.colors["descriptionForeground"],
            fontFamily = FontFamily.Monospace,
            fontSize = size.sp,
            lineHeight = (size + 5).sp,
        )
    }
}

/** Something ssh wants to know: a password, or whether an unknown server is the right one. */
@Composable
internal fun QuestionDialog(client: ServerClient, question: ServerQuestion) {
    val colors = LaceTheme.colors
    var answer by remember(question) { mutableStateOf("") }
    val decline = { client.answer(question, null) }
    CardDialog(
        onDismissRequest = decline,
        title = { Text(stringResource(R.string.ssh_question)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (question.isRepeated) {
                    Text(stringResource(R.string.ssh_not_accepted), color = colors["errorForeground"], fontSize = 13.sp)
                }
                Text(visible(question.text).trim(), color = colors["foreground"], fontSize = 13.sp)
                if (!question.isConfirmation) {
                    CodeField(answer, R.string.answer, maxLines = 1, isSecret = true) { answer = it }
                    Hint(R.string.ssh_question_help)
                }
            }
        },
        confirmButton = {
            if (question.isConfirmation) {
                TextAction(R.string.ssh_yes) { client.answer(question, "yes") }
            } else {
                TextAction(R.string.send) { client.answer(question, answer) }
            }
        },
        dismissButton = {
            TextAction(if (question.isConfirmation) R.string.ssh_no else R.string.cancel, onClick = decline)
        },
    )
}

@Composable
internal fun ServersDialog(workbench: Workbench) {
    val colors = LaceTheme.colors
    val servers = workbench.servers
    var address by remember { mutableStateOf("") }
    var hosts by remember { mutableStateOf<SshHosts?>(null) }
    val close = { workbench.isServersOpen = false }
    val connect = { server: String ->
        close()
        servers.switchTo(server)
    }
    LaunchedEffect(Unit) {
        hosts = try {
            servers.hosts()
        } catch (_: HostException) {
            null
        }
    }
    val recent = servers.list.recent
    val configured = hosts?.names.orEmpty() - recent.toSet()
    CardDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.connect_to_server)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.ssh_address), color = colors["foreground"], fontSize = 13.sp)
                CodeField(address, R.string.ssh_address, maxLines = 1) { address = it }
                Hint(R.string.ssh_help)
                if (hosts?.isInstalled == false) {
                    Text(stringResource(R.string.ssh_missing), color = colors["errorForeground"], fontSize = 13.sp)
                }
                if (recent.isNotEmpty()) {
                    Hint(R.string.recent)
                    recent.forEach { server ->
                        SshHostRow(server, onForget = { servers.forget(server) }) { connect(server) }
                    }
                }
                if (configured.isNotEmpty()) {
                    Hint(R.string.ssh_config_hosts)
                    configured.forEach { server -> SshHostRow(server, onForget = null) { connect(server) } }
                }
            }
        },
        confirmButton = {
            TextAction(R.string.ssh_connect, enabled = address.isNotBlank()) { connect(address.trim()) }
        },
        dismissButton = { TextAction(R.string.cancel, onClick = close) },
    )
}

@Composable
private fun SshHostRow(server: String, onForget: (() -> Unit)?, onOpen: () -> Unit) {
    val colors = LaceTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable(role = Role.Button, onClick = onOpen)
            .heightIn(min = 48.dp)
            .padding(start = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(Codicon.Remote, null, color = colors["icon.foreground"])
        Text(
            text = visibleProse(server),
            modifier = Modifier.weight(1f),
            color = colors["foreground"],
            fontSize = 14.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (onForget != null) IconAction(Codicon.Close, R.string.remove_recent, onClick = onForget)
    }
}

private val Problem.serverMessage: Int
    @StringRes get() = when (this) {
        Problem.NoTermux -> R.string.problem_server_no_termux
        Problem.SshMissing -> R.string.ssh_missing
        Problem.ServerNameOdd -> R.string.problem_server_name
        Problem.ServerRefused -> R.string.problem_server_refused
        Problem.ServerWithoutBash -> R.string.problem_server_no_bash
        Problem.ServerUnsupported -> R.string.problem_server_unsupported
        Problem.Declined -> R.string.problem_server_declined
        Problem.NothingArrived, Problem.HostDidNotConnect -> R.string.problem_server_no_answer
        Problem.CannotReachApp -> R.string.problem_server_tunnel
        Problem.DownloadDamaged -> R.string.problem_download_damaged
        Problem.CannotWrite -> R.string.problem_server_cannot_write
        Problem.ScriptFailed -> R.string.problem_server_script
        Problem.OtherProtocol -> R.string.problem_server_version
        Problem.Disconnected -> R.string.problem_server_disconnected
        Problem.ExternalAppsOff, Problem.TermuxNotReady, Problem.StartRefused, Problem.Internal ->
            R.string.problem_internal
    }
