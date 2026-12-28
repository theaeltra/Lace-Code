package io.github.theaeltra.lacecode.workbench

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import io.github.theaeltra.lacecode.BuildConfig
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.HostText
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
    if (workbench.isPaletteOpen) Palette(workbench)
    if (workbench.isStatusOpen) StatusSheet(workbench)
    if (workbench.isKeyRowOpen) KeyRowDialog(workbench)
    if (workbench.isAgentOpen) AgentDialog(workbench)
    project?.terminals?.closing?.let { StopDialog(project.terminals, it) }
    project?.terminals?.active?.let { session ->
        session.pasteQuestion?.let { PasteDialog(workbench, session, it) }
    }
    if (workbench.isAboutOpen) About { workbench.isAboutOpen = false }
}

@Composable
private fun CloseDialog(editors: Editors, file: OpenFile) {
    AlertDialog(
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
    AlertDialog(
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
    AlertDialog(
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
    var isShown by remember { mutableStateOf(workbench.state.showsKeyRow) }
    var keys by remember { mutableStateOf(workbench.state.keyRow ?: DEFAULT_ROW_KEYS) }
    val close = { workbench.isKeyRowOpen = false }
    AlertDialog(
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
private fun AgentDialog(workbench: Workbench) {
    var command by remember { mutableStateOf(workbench.state.agent ?: DEFAULT_AGENT) }
    val close = { workbench.isAgentOpen = false }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.choose_agent)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CodeField(command, R.string.agent_command, maxLines = 1) { command = it.replace("\n", "") }
                Hint(R.string.agent_help)
            }
        },
        confirmButton = {
            TextAction(R.string.save) {
                close()
                workbench.chooseAgent(command.trim().takeIf { it.isNotEmpty() && it != DEFAULT_AGENT })
            }
        },
        dismissButton = { TextAction(R.string.cancel, onClick = close) },
    )
}

@Composable
private fun StopDialog(terminals: Terminals, session: TerminalSession) {
    AlertDialog(
        onDismissRequest = { terminals.closing = null },
        title = { Text(stringResource(R.string.stop_program, session.process.orEmpty())) },
        text = { Text(stringResource(R.string.stop_program_help)) },
        confirmButton = { TextAction(R.string.stop) { terminals.closeNow(session) } },
        dismissButton = { TextAction(R.string.cancel) { terminals.closing = null } },
    )
}

@Composable
private fun PasteDialog(workbench: Workbench, session: TerminalSession, text: String) {
    AlertDialog(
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
private fun CodeField(value: String, @StringRes label: Int, maxLines: Int, onChange: (String) -> Unit) {
    val colors = LaceTheme.colors
    val description = stringResource(label)
    BasicTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier
            .fillMaxWidth()
            .background(colors["input.background"], MaterialTheme.shapes.small)
            .padding(12.dp)
            .semantics { contentDescription = description },
        textStyle = TextStyle(
            color = colors["input.foreground"],
            fontFamily = FontFamily.Monospace,
            fontSize = 14.sp,
        ),
        cursorBrush = SolidColor(colors["editorCursor.foreground"]),
        maxLines = maxLines,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
        ),
    )
}

@Composable
private fun Hint(@StringRes text: Int) {
    Text(stringResource(text), color = LaceTheme.colors["descriptionForeground"], fontSize = 12.sp)
}

@Composable
private fun CheckRow(@StringRes label: Int, isChecked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(isChecked, role = Role.Checkbox, onValueChange = onChange)
            .heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = isChecked, onCheckedChange = null)
        Text(stringResource(label), Modifier.weight(1f))
    }
}

@Composable
private fun Palette(workbench: Workbench) {
    val colors = LaceTheme.colors
    var filter by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val commands = workbench.commands
        .filter { it.isInPalette && it.isEnabled() }
        .map { it to stringResource(it.title) }
    val words = filter.trim().split(' ')
    val found = commands.filter { (_, title) -> words.all { title.contains(it, ignoreCase = true) } }
    val close = { workbench.isPaletteOpen = false }
    val run = { command: WorkbenchCommand ->
        close()
        command.run()
    }
    val label = stringResource(R.string.command_palette)

    Dialog(onDismissRequest = close) {
        LaunchedEffect(Unit) { focus.requestFocus() }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors["editorWidget.background"], MaterialTheme.shapes.medium)
                .padding(8.dp),
        ) {
            BasicTextField(
                value = filter,
                onValueChange = { filter = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors["input.background"], MaterialTheme.shapes.small)
                    .padding(12.dp)
                    .focusRequester(focus)
                    .semantics { contentDescription = label },
                textStyle = TextStyle(color = colors["input.foreground"], fontSize = 14.sp),
                cursorBrush = SolidColor(colors["editorCursor.foreground"]),
                singleLine = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { found.firstOrNull()?.let { run(it.first) } }),
            )
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 400.dp).padding(top = 8.dp)) {
                items(found, key = { it.first.id }) { (command, title) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable(role = Role.Button) { run(command) }
                            .padding(horizontal = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(title, modifier = Modifier.weight(1f), color = colors["foreground"])
                        command.shortcut?.let {
                            Text(it.label, color = colors["descriptionForeground"], fontSize = 12.sp)
                        }
                    }
                }
            }
            if (found.isEmpty()) {
                Text(
                    text = stringResource(R.string.no_commands),
                    modifier = Modifier.padding(8.dp),
                    color = colors["descriptionForeground"],
                )
            }
        }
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
            workbench.document?.let {
                Fact(R.string.line_endings, if (it.hasWindowsLineEndings) "CRLF" else "LF")
                Fact(R.string.encoding, "UTF-8")
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .toggleable(workbench.state.wrap, role = Role.Switch) { workbench.toggleWrap() }
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.word_wrap),
                    modifier = Modifier.weight(1f),
                    color = LaceTheme.colors["foreground"],
                )
                Switch(checked = workbench.state.wrap, onCheckedChange = null)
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
private fun About(onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.app_name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.about_version, BuildConfig.VERSION_NAME))
                Text(stringResource(R.string.about_license))
                Text(stringResource(R.string.about_credits))
            }
        },
        confirmButton = { TextAction(R.string.close, onClick = onClose) },
    )
}
