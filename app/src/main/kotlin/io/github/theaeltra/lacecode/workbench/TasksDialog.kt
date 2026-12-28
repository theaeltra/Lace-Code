package io.github.theaeltra.lacecode.workbench

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.theme.LaceTheme

/** The commands that can be run with one tap. */
@Composable
internal fun TasksDialog(workbench: Workbench, project: Project) {
    val tasks = project.tasks
    var isEditing by remember { mutableStateOf(false) }
    var edited by remember { mutableStateOf<SavedCommand?>(null) }
    if (isEditing) {
        CommandDialog(tasks, edited) { isEditing = false }
        return
    }

    val close = { tasks.isOpen = false }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.run_task)) },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                if (tasks.saved.isNotEmpty()) item { Heading(R.string.saved_commands) }
                items(tasks.saved) { command ->
                    TaskRow(
                        name = command.name,
                        command = command.command,
                        onEdit = {
                            edited = command
                            isEditing = true
                        },
                    ) {
                        close()
                        tasks.run(command)
                    }
                }
                if (tasks.fromFile.isNotEmpty()) item { Heading(R.string.tasks_from_file) }
                items(tasks.fromFile) { task ->
                    TaskRow(task.label, task.steps.lastOrNull()?.command.orEmpty()) {
                        close()
                        tasks.run(task)
                    }
                }
                tasks.problem?.let { problem ->
                    item {
                        Text(
                            text = problem.text(),
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = LaceTheme.colors["errorForeground"],
                        )
                    }
                }
                if (tasks.needsTrust) {
                    item {
                        Hint(R.string.tasks_need_trust)
                        TextAction(R.string.trust_folder) {
                            workbench.trust(project.root)
                            tasks.open()
                        }
                    }
                } else if (tasks.saved.isEmpty() && tasks.fromFile.isEmpty() && tasks.problem == null) {
                    item { Hint(R.string.no_tasks) }
                }
            }
        },
        confirmButton = {
            TextAction(R.string.add_command) {
                edited = null
                isEditing = true
            }
        },
        dismissButton = { TextAction(R.string.close, onClick = close) },
    )
}

@Composable
private fun Heading(@StringRes text: Int) {
    Text(
        text = stringResource(text),
        modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
        color = LaceTheme.colors["descriptionForeground"],
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
    )
}

@Composable
private fun TaskRow(name: String, command: String, onEdit: (() -> Unit)? = null, onRun: () -> Unit) {
    val colors = LaceTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.run), onClick = onRun),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
            Text(name, color = colors["foreground"], maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (command.isNotEmpty() && command != name) {
                Text(
                    text = command,
                    color = colors["descriptionForeground"],
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (onEdit != null) IconAction(Codicon.Edit, R.string.edit_command, onClick = onEdit)
    }
}

@Composable
private fun CommandDialog(tasks: Tasks, old: SavedCommand?, onClose: () -> Unit) {
    var name by remember { mutableStateOf(old?.name.orEmpty()) }
    var command by remember { mutableStateOf(old?.command.orEmpty()) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(if (old == null) R.string.add_command else R.string.edit_command)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CodeField(command, R.string.command_line, maxLines = 3) { typed ->
                    command = typed.filterNot { it.isISOControl() }
                }
                CodeField(name, R.string.command_name, maxLines = 1) { typed ->
                    name = typed.filterNot { it.isISOControl() }
                }
                if (old != null) {
                    TextAction(R.string.delete) {
                        tasks.delete(old)
                        onClose()
                    }
                }
            }
        },
        confirmButton = {
            TextAction(R.string.save, enabled = command.isNotBlank()) {
                val line = command.trim()
                tasks.save(old, SavedCommand(name.trim().ifEmpty { line }, line))
                onClose()
            }
        },
        dismissButton = { TextAction(R.string.cancel, onClick = onClose) },
    )
}
