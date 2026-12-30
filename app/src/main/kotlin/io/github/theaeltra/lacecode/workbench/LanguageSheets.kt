package io.github.theaeltra.lacecode.workbench

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.readMarkdown
import io.github.theaeltra.lacecode.agent.visible
import io.github.theaeltra.lacecode.agent.visibleProse
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.language.Severity
import io.github.theaeltra.lacecode.theme.LaceTheme

@Composable
internal fun LanguageSheets(workbench: Workbench, project: Project) {
    val tools = workbench.tools
    if (tools.isProblemsOpen) ProblemsSheet(workbench, project)
    if (tools.info != null) InfoSheet(workbench, project)
    if (tools.places != null) PlacesSheet(workbench, project)
    if (tools.fixes != null) FixesSheet(tools)
    tools.formatters?.let { FormattersSheet(tools, it) }
    tools.renaming?.let { RenameDialog(tools, it) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Sheet(@StringRes title: Int, onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(onDismissRequest = onClose) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 8.dp)) {
            Text(
                text = stringResource(title),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                color = LaceTheme.colors["foreground"],
                fontWeight = FontWeight.Medium,
            )
            content()
        }
    }
}

@Composable
private fun FileTitle(text: String) = Text(
    text = text,
    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
    color = LaceTheme.colors["descriptionForeground"],
    fontSize = 12.sp,
    maxLines = 1,
    overflow = TextOverflow.StartEllipsis,
)

@Composable
internal fun SeverityGlyph(severity: Severity) {
    val (icon, color) = when (severity) {
        Severity.Error -> Codicon.Error to "editorError.foreground"
        Severity.Warning -> Codicon.Warning to "editorWarning.foreground"
        Severity.Information, Severity.Hint -> Codicon.Info to "editorInfo.foreground"
    }
    Glyph(icon, stringResource(nameOf(severity)), size = 14.dp, color = LaceTheme.colors[color])
}

private fun nameOf(severity: Severity) = when (severity) {
    Severity.Error -> R.string.severity_error
    Severity.Warning -> R.string.severity_warning
    Severity.Information, Severity.Hint -> R.string.severity_info
}

@Composable
private fun ProblemsSheet(workbench: Workbench, project: Project) {
    val tools = workbench.tools
    val servers = project.servers
    val all = remember(servers.errors, servers.warnings) { servers.problems() }
    Sheet(R.string.problems, onClose = { tools.isProblemsOpen = false }) {
        if (all.isEmpty()) {
            Text(
                text = stringResource(R.string.no_problems),
                modifier = Modifier.padding(16.dp),
                color = LaceTheme.colors["descriptionForeground"],
            )
        }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
            for ((path, problems) in all) {
                item(key = path.text) { FileTitle(HostText.display(path.relativeTo(project.root))) }
                items(problems) { problem ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) { tools.go(path, problem) }
                            .heightIn(min = 48.dp)
                            .padding(start = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SeverityGlyph(problem.severity)
                        Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                            Text(
                                text = visibleProse(problem.message),
                                color = LaceTheme.colors["foreground"],
                                fontSize = 13.sp,
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val start = problem.span.start
                            val place = stringResource(R.string.line_and_column, start.line + 1, start.character + 1)
                            Text(
                                text = listOfNotNull(place, problem.source).joinToString(" · "),
                                color = LaceTheme.colors["descriptionForeground"],
                                fontSize = 11.sp,
                            )
                        }
                        IconAction(Codicon.Sparkle, R.string.ask_agent_about) {
                            tools.isProblemsOpen = false
                            workbench.askAgentAboutProblem(path, problem)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoSheet(workbench: Workbench, project: Project) {
    val tools = workbench.tools
    val blocks = remember(tools.info) { readMarkdown(tools.info.orEmpty()) }
    val place = remember(project, workbench.state.home) {
        AgentPlace(project.root, workbench.state.home, { tools.info = null; workbench.openLinkOfAgent(it) }, workbench::refuseLink)
    }
    Sheet(R.string.show_info, onClose = { tools.info = null }) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
            items(blocks) { MessageBlock(it, place) }
        }
    }
}

@Composable
private fun PlacesSheet(workbench: Workbench, project: Project) {
    val tools = workbench.tools
    val files = remember(tools.places) { tools.places.orEmpty().groupBy { it.path } }
    Sheet(R.string.places, onClose = { tools.places = null }) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
            for ((path, places) in files) {
                item(key = path.text) {
                    val shown = if (path.isIn(project.root)) HostText.display(path.relativeTo(project.root)) else path.display(workbench.state.home)
                    FileTitle(shown)
                }
                items(places) { place ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) { tools.go(place) }
                            .heightIn(min = 40.dp)
                            .padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(place.line.toString(), color = LaceTheme.colors["descriptionForeground"], style = CodeStyle)
                        Text(
                            text = visible(place.text),
                            color = LaceTheme.colors["foreground"],
                            style = CodeStyle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FixesSheet(tools: LanguageTools) {
    Sheet(R.string.quick_fix, onClose = { tools.fixes = null }) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
            items(tools.fixes.orEmpty()) { fix ->
                Text(
                    text = visibleProse(fix.title),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button) { tools.use(fix) }
                        .heightIn(min = 48.dp)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    color = LaceTheme.colors["foreground"],
                )
            }
        }
    }
}

@Composable
private fun FormattersSheet(tools: LanguageTools, formatters: List<Formatter>) {
    Sheet(R.string.choose_formatter, onClose = { tools.formatters = null }) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
            items(formatters) { formatter ->
                Text(
                    text = visibleProse(formatter.name),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button) { tools.use(formatter) }
                        .heightIn(min = 48.dp)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    color = LaceTheme.colors["foreground"],
                )
            }
        }
    }
}

@Composable
private fun RenameDialog(tools: LanguageTools, renaming: Renaming) {
    val close = { tools.renaming = null }
    val focus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.rename_symbol)) },
        text = {
            QueryField(
                value = renaming.name,
                label = R.string.new_name,
                onValueChange = { renaming.name = it },
                onEnter = { tools.rename(renaming) },
                onKey = { false },
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
            LaunchedEffect(renaming) { focus.requestFocus() }
        },
        confirmButton = {
            TextAction(R.string.rename, enabled = renaming.name.text.isNotBlank()) { tools.rename(renaming) }
        },
        dismissButton = { TextAction(R.string.cancel, onClick = close) },
    )
}

/** What the language server of the file does, for the sheet of the status bar. */
@Composable
internal fun ServerRow(workbench: Workbench, project: Project, file: OpenFile) {
    val server = project.servers.serverFor(file) ?: return
    val colors = LaceTheme.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.language_server), color = colors["descriptionForeground"])
            Text("${server.known.name}: ${stringResource(nameOf(server.state))}", color = colors["foreground"])
        }
        server.problem?.let {
            Text(
                text = visible(it),
                modifier = Modifier.padding(top = 4.dp),
                color = colors["errorForeground"],
                fontSize = 12.sp,
                maxLines = 8,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val isBroken = server.state == ServerState.Missing || server.state == ServerState.Failed
        val canInstall = isBroken && workbench.server == null
        if (canInstall) {
            Text(
                text = stringResource(R.string.server_install_hint, server.known.install),
                modifier = Modifier.padding(top = 4.dp),
                color = colors["descriptionForeground"],
                fontSize = 12.sp,
            )
        }
        Row(Modifier.align(Alignment.End)) {
            if (canInstall) {
                TextAction(R.string.install_in_terminal) {
                    workbench.isStatusOpen = false
                    project.terminals.openWith(server.known.install)
                }
            }
            TextAction(R.string.restart_server) { project.servers.restart(server) }
        }
    }
}
