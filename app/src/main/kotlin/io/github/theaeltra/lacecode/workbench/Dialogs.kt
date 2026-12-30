package io.github.theaeltra.lacecode.workbench

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.BuildConfig
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.BUILT_IN_AGENT
import io.github.theaeltra.lacecode.agent.KNOWN_AGENTS
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.settings.Settings
import io.github.theaeltra.lacecode.terminal.TerminalSession
import io.github.theaeltra.lacecode.theme.LaceTheme

@Composable
internal fun Dialogs(workbench: Workbench) {
    val project = workbench.project
    val closing = project?.editors?.closing
    val question = project?.explorer?.question
    if (project != null && closing != null) CloseDialog(project.editors, closing)
    if (question != null) ConflictDialog(question)
    workbench.transfers.question?.let { ExportDialog(workbench.transfers, it) }
    if (workbench.isStatusOpen) StatusSheet(workbench)
    val showExtensions = {
        workbench.themes.isOpen = false
        workbench.iconThemes.isOpen = false
        workbench.showSideBar(SideView.Extensions)
    }
    if (workbench.themes.isOpen) {
        ThemeSheet(workbench.themes, onMore = showExtensions.takeIf { project != null })
    }
    if (workbench.iconThemes.isOpen) {
        IconThemeSheet(workbench.iconThemes, onMore = showExtensions.takeIf { project != null })
    }
    if (workbench.isKeyRowOpen) KeyRowDialog(workbench)
    if (workbench.isSnippetsOpen) SnippetDialog(workbench)
    project?.let { LanguageSheets(workbench, it) }
    if (workbench.isAgentOpen) AgentDialog(workbench)
    if (workbench.isKeysOpen || workbench.editedService != null) ServicesDialog(workbench)
    if (workbench.isCopilotOpen) CopilotDialog(workbench)
    if (workbench.isSkillsOpen) SkillsDialog(workbench)
    if (workbench.isCloneOpen) CloneDialog(workbench)
    if (workbench.isServersOpen) ServersDialog(workbench)
    project?.let { if (it.tasks.isOpen) TasksDialog(workbench, it) }
    if (workbench.isTrustOpen && project != null) TrustDialog(workbench, project)
    project?.extensionHost?.let { ExtensionDialogs(it) }
    workbench.programs.asking?.let { TurnOnDialog(workbench.programs, it) }
    if (workbench.isExtensionCloneOpen) CloneExtensionDialog(workbench)
    project?.terminals?.closing?.let { StopDialog(project.terminals, it) }
    project?.terminals?.active?.let { session ->
        session.pasteQuestion?.let { PasteDialog(workbench, session, it) }
    }
    if (workbench.isAboutOpen) {
        val close = { workbench.isAboutOpen = false }
        About(
            onLicenses = {
                close()
                workbench.openPage(Page.Licenses)
            },
            onClose = close,
        )
    }
}

@Composable
private fun CloseDialog(editors: Editors, file: OpenFile) {
    CardDialog(
        onDismissRequest = { editors.closing = null },
        title = { Text(stringResource(R.string.save_changes_to, HostText.display(file.path.name))) },
        text = { Text(stringResource(R.string.changes_will_be_lost)) },
        confirmButton = { TextAction(R.string.save) { editors.saveAndClose(file) } },
        dismissButton = {
            Row {
                TextAction(R.string.dont_save) { editors.closeNow(file) }
                TextAction(R.string.cancel) { editors.closing = null }
            }
        },
    )
}

@Composable
private fun ConflictDialog(question: ConflictQuestion) {
    var forAll by remember(question) { mutableStateOf(false) }
    val answer = { choice: ConflictChoice ->
        question.answer.complete(ConflictAnswer(choice, forAll))
        Unit
    }
    CardDialog(
        onDismissRequest = { answer(ConflictChoice.Stop) },
        title = { Text(stringResource(R.string.item_exists, question.name)) },
        text = {
            Column {
                Text(stringResource(R.string.replaced_goes_to_trash))
                if (question.isSeveral) CheckRow(R.string.do_this_for_all, forAll) { forAll = it }
            }
        },
        confirmButton = { TextAction(R.string.replace) { answer(ConflictChoice.Replace) } },
        dismissButton = {
            Row {
                TextAction(R.string.keep_both) { answer(ConflictChoice.KeepBoth) }
                if (question.isSeveral) {
                    TextAction(R.string.skip) { answer(ConflictChoice.Skip) }
                } else {
                    TextAction(R.string.cancel) { answer(ConflictChoice.Stop) }
                }
            }
        },
    )
}

@Composable
private fun ExportDialog(transfers: Transfers, question: ExportQuestion) {
    var skipIgnored by remember(question) { mutableStateOf(true) }
    CardDialog(
        onDismissRequest = { transfers.question = null },
        title = { Text(stringResource(if (question.isShare) R.string.share_as_zip else R.string.export_as_zip)) },
        text = { CheckRow(R.string.leave_out_ignored, skipIgnored) { skipIgnored = it } },
        confirmButton = {
            TextAction(if (question.isShare) R.string.share else R.string.export) {
                transfers.answer(question, skipIgnored)
            }
        },
        dismissButton = { TextAction(R.string.cancel) { transfers.question = null } },
    )
}

/** The keys are written as text, which adds, removes, and reorders them without a screen of its own. */
@Composable
private fun KeyRowDialog(workbench: Workbench) {
    var isShown by remember { mutableStateOf(workbench.settings.values[Settings.ShowsKeyRow]) }
    var keys by remember { mutableStateOf(workbench.settings.values[Settings.RowKeys]) }
    val close = { workbench.isKeyRowOpen = false }
    CardDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.key_row)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CheckRow(R.string.show_key_row, isShown) { isShown = it }
                CodeField(keys, R.string.keys, maxLines = 5) { keys = it }
                Hint(R.string.key_row_help)
            }
        },
        confirmButton = {
            TextAction(R.string.save) {
                close()
                workbench.setKeyRow(isShown, keys.takeIf { it.isNotBlank() && it != DEFAULT_ROW_KEYS })
            }
        },
        dismissButton = {
            Row {
                TextAction(R.string.reset) { keys = DEFAULT_ROW_KEYS }
                TextAction(R.string.cancel, onClick = close)
            }
        },
    )
}

@Composable
private fun ChoiceRow(label: String, isChosen: Boolean, onChoose: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(isChosen, role = Role.RadioButton, onClick = onChoose)
            .heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = isChosen, onClick = null)
        Text(label)
    }
}

@Composable
private fun AgentDialog(workbench: Workbench) {
    var command by remember { mutableStateOf(workbench.settings.values[Settings.TerminalAgent]) }
    var panel by remember { mutableStateOf(workbench.settings.values[Settings.AgentCommand]) }
    val close = { workbench.isAgentOpen = false }
    CardDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.choose_agent)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (known in KNOWN_AGENTS) {
                    val isChosen = panel == known.command && (known.terminal == null || command == known.terminal)
                    ChoiceRow(known.name, isChosen) {
                        panel = known.command
                        known.terminal?.let { command = it }
                    }
                }
                if (panel.trim() == BUILT_IN_AGENT) Hint(R.string.built_in_agent_help)
                Text(stringResource(R.string.panel_agent_command))
                CodeField(panel, R.string.panel_agent_command, maxLines = 1) { panel = it.replace("\n", "") }
                Hint(R.string.panel_agent_help)
                Text(stringResource(R.string.agent_command))
                CodeField(command, R.string.agent_command, maxLines = 1) { command = it.replace("\n", "") }
                Hint(R.string.agent_help)
            }
        },
        confirmButton = {
            TextAction(R.string.save) {
                close()
                workbench.chooseAgent(command.trim().takeIf { it.isNotEmpty() && it != DEFAULT_AGENT })
                workbench.choosePanelAgent(panel.trim().takeIf { it.isNotEmpty() && it != DEFAULT_PANEL_AGENT })
                val needsKey = panel.trim() == BUILT_IN_AGENT && workbench.services.all.isEmpty()
                if (needsKey) workbench.isKeysOpen = true
            }
        },
        dismissButton = { TextAction(R.string.cancel, onClick = close) },
    )
}

@Composable
private fun CloneDialog(workbench: Workbench) {
    var address by remember { mutableStateOf("") }
    val close = { workbench.isCloneOpen = false }
    CardDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.clone_repository)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CodeField(address, R.string.repository_address, maxLines = 3) { address = it.replace("\n", "") }
                Hint(R.string.clone_help)
            }
        },
        confirmButton = {
            TextAction(R.string.choose_folder, enabled = repositoryName(address) != null) {
                close()
                workbench.clone(address.trim())
            }
        },
        dismissButton = { TextAction(R.string.cancel, onClick = close) },
    )
}

@Composable
private fun TrustDialog(workbench: Workbench, project: Project) {
    val root = project.root
    val home = workbench.state.home
    val close = { workbench.isTrustOpen = false }
    if (workbench.state.trusts(root)) {
        CardDialog(
            onDismissRequest = close,
            title = { Text(stringResource(R.string.folder_is_trusted, project.name)) },
            text = { Text(stringResource(R.string.trusted_help)) },
            confirmButton = { TextAction(R.string.close, onClick = close) },
            dismissButton = {
                TextAction(R.string.stop_trusting) {
                    close()
                    workbench.distrust(root)
                }
            },
        )
        return
    }
    val parent = root.parent?.takeIf { home != null && it != home && it.isIn(home) }
    var withParent by remember { mutableStateOf(false) }
    CardDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.trust_question, project.name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.trust_help))
                if (parent != null) {
                    CheckRow(R.string.trust_parent, withParent, parent.display(home)) { withParent = it }
                }
            }
        },
        confirmButton = {
            TextAction(R.string.trust_folder) {
                close()
                workbench.trust(if (withParent && parent != null) parent else root)
            }
        },
        dismissButton = { TextAction(R.string.cancel, onClick = close) },
    )
}

@Composable
private fun StopDialog(terminals: Terminals, session: TerminalSession) {
    CardDialog(
        onDismissRequest = { terminals.closing = null },
        title = { Text(stringResource(R.string.stop_program, session.process.orEmpty())) },
        text = { Text(stringResource(R.string.stop_program_help)) },
        confirmButton = { TextAction(R.string.stop) { terminals.closeNow(session) } },
        dismissButton = { TextAction(R.string.cancel) { terminals.closing = null } },
    )
}

@Composable
private fun PasteDialog(workbench: Workbench, session: TerminalSession, text: String) {
    CardDialog(
        onDismissRequest = { session.pasteQuestion = null },
        title = { Text(stringResource(R.string.paste_lines, text.trimEnd().lines().size)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.paste_lines_help))
                Text(
                    text = text.take(PASTE_PREVIEW),
                    color = LaceTheme.colors["descriptionForeground"],
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    maxLines = 8,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        confirmButton = {
            TextAction(R.string.paste) {
                session.pasteQuestion = null
                workbench.pasteInTerminal(text)
            }
        },
        dismissButton = { TextAction(R.string.cancel) { session.pasteQuestion = null } },
    )
}

private const val PASTE_PREVIEW = 1_000

@Composable
internal fun CodeField(
    value: String,
    @StringRes label: Int,
    maxLines: Int,
    isSecret: Boolean = false,
    onChange: (String) -> Unit,
) {
    val colors = LaceTheme.colors
    val description = stringResource(label)
    BasicTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier
            .fillMaxWidth()
            .background(colors["input.background"], MaterialTheme.shapes.small)
            .border(1.dp, colors["input.border"], MaterialTheme.shapes.small)
            .padding(12.dp)
            .semantics { contentDescription = description },
        textStyle = TextStyle(
            color = colors["input.foreground"],
            fontFamily = FontFamily.Monospace,
            fontSize = 14.sp,
        ),
        cursorBrush = SolidColor(colors["editorCursor.foreground"]),
        maxLines = maxLines,
        visualTransformation = if (isSecret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            keyboardType = if (isSecret) KeyboardType.Password else KeyboardType.Text,
        ),
    )
}

@Composable
internal fun Hint(@StringRes text: Int) {
    Text(stringResource(text), color = LaceTheme.colors["descriptionForeground"], fontSize = 12.sp)
}

@Composable
private fun CheckRow(
    @StringRes label: Int,
    isChecked: Boolean,
    argument: String = "",
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(isChecked, role = Role.Checkbox, onValueChange = onChange)
            .heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = isChecked, onCheckedChange = null)
        Text(stringResource(label, argument), Modifier.weight(1f))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StatusSheet(workbench: Workbench) {
    val file = workbench.activeFile
    val project = workbench.project
    if (file == null || project == null) {
        LaunchedEffect(Unit) { workbench.isStatusOpen = false }
        return
    }
    ModalBottomSheet(onDismissRequest = { workbench.isStatusOpen = false }) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 16.dp)) {
            Fact(R.string.file, HostText.display(file.path.relativeTo(project.root)))
            Fact(R.string.language, languageOf(file))
            project.git.repository?.branch?.let { Fact(R.string.branch, it) }
            workbench.document?.let {
                Fact(R.string.line_endings, if (it.hasWindowsLineEndings) "CRLF" else "LF")
                Fact(R.string.encoding, "UTF-8")
            }
            ServerRow(workbench, project, file)
            project.extensionHost?.let { host -> StatusRows(host) { workbench.isStatusOpen = false } }
            TextAction(R.string.problems, Modifier.padding(horizontal = 4.dp)) {
                workbench.isStatusOpen = false
                workbench.tools.isProblemsOpen = true
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .toggleable(workbench.wraps, role = Role.Switch) { workbench.toggleWrap() }
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.word_wrap),
                    modifier = Modifier.weight(1f),
                    color = LaceTheme.colors["foreground"],
                )
                Switch(checked = workbench.wraps, onCheckedChange = null)
            }
        }
    }
}

@Composable
private fun Fact(label: Int, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(label), color = LaceTheme.colors["descriptionForeground"])
        Text(value, color = LaceTheme.colors["foreground"])
    }
}

@Composable
private fun About(onLicenses: () -> Unit, onClose: () -> Unit) {
    CardDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.app_name)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.about_version, BuildConfig.VERSION_NAME))
                Text(stringResource(R.string.about_license))
                Text(stringResource(R.string.about_credits))
            }
        },
        confirmButton = { TextAction(R.string.close, onClick = onClose) },
        dismissButton = { TextAction(R.string.licenses, onClick = onLicenses) },
    )
}
