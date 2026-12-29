package io.github.theaeltra.lacecode.workbench

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.nativeKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.theme.LaceTheme

@Composable
internal fun ShortcutsScreen(workbench: Workbench) {
    val colors = LaceTheme.colors
    val resources = LocalResources.current
    var query by remember { mutableStateOf(TextFieldValue()) }
    var asked by remember { mutableStateOf<String?>(null) }
    val words = query.text.split(' ').filter(String::isNotEmpty)
    val found = workbench.commands
        .filter { command ->
            val text = "${resources.getString(command.title)} ${command.id} ${command.shortcut?.label.orEmpty()}"
            words.all { text.contains(it, ignoreCase = true) }
        }
        .sortedBy { resources.getString(it.title).lowercase() }
    PageFrame(workbench, R.string.keyboard_shortcuts) {
        Column(Modifier.fillMaxSize()) {
            QueryField(
                value = query,
                label = R.string.search_shortcuts,
                onValueChange = { query = it },
                onEnter = {},
                onKey = { false },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                isWrong = false,
            )
            LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(bottom = 64.dp)) {
                items(found, key = { it.id }) { command ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) { asked = command.id }
                            .heightIn(min = 48.dp)
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(command.title), color = colors["foreground"])
                            Text(command.id, color = colors["descriptionForeground"], fontSize = 12.sp)
                        }
                        Text(
                            text = command.shortcut?.label ?: stringResource(R.string.no_shortcut),
                            color = colors[if (command.isOwn) "textLink.foreground" else "descriptionForeground"],
                        )
                    }
                }
            }
        }
    }
    asked?.let { id ->
        workbench.commands.find { it.id == id }?.let { ShortcutDialog(workbench, it) { asked = null } }
    }
}

@Composable
private fun ShortcutDialog(workbench: Workbench, command: WorkbenchCommand, onClose: () -> Unit) {
    val colors = LaceTheme.colors
    val resources = LocalResources.current
    val now = command.shortcut
    var ctrl by remember { mutableStateOf(now?.ctrl ?: true) }
    var shift by remember { mutableStateOf(now?.shift ?: false) }
    var alt by remember { mutableStateOf(now?.alt ?: false) }
    var key by remember { mutableStateOf(now?.let { keyName(it.keyCode) }.orEmpty()) }
    val wanted = shortcutOf(key)?.takeIf { '+' !in key }?.copy(ctrl = ctrl, shift = shift, alt = alt)
    val isPossible = wanted != null && wanted.leavesTyping
    val others = workbench.commands
        .filter { it.id != command.id && wanted != null && it.shortcut?.isSame(wanted) == true }
        .joinToString { resources.getString(it.title) }
    val use = { shortcut: Shortcut? ->
        workbench.shortcuts.change(command, shortcut)
        onClose()
    }

    /** A combination pressed on a hardware keyboard is taken over. Plain letters are typed into the field. */
    fun onKey(event: KeyEvent): Boolean {
        val name = keyName(event.keyCode) ?: return false
        val isFunctionKey = event.keyCode in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12
        if (!event.isCtrlPressed && !event.isAltPressed && !isFunctionKey) return false
        if (event.action == KeyEvent.ACTION_DOWN) {
            ctrl = event.isCtrlPressed
            shift = event.isShiftPressed
            alt = event.isAltPressed
            key = name
        }
        return true
    }

    AlertDialog(
        onDismissRequest = onClose,
        modifier = Modifier.onPreviewKeyEvent { onKey(it.nativeKeyEvent) },
        title = { Text(stringResource(command.title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ModifierKey("Ctrl", ctrl) { ctrl = it }
                    ModifierKey("Shift", shift) { shift = it }
                    ModifierKey("Alt", alt) { alt = it }
                }
                CodeField(key, R.string.shortcut_key, maxLines = 1) { key = it.trim() }
                Hint(R.string.shortcut_help)
                if (key.isNotEmpty() && !isPossible) {
                    Text(
                        text = stringResource(R.string.shortcut_not_possible),
                        color = colors["errorForeground"],
                        fontSize = 12.sp,
                    )
                }
                if (others.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.shortcut_taken, others),
                        color = colors["editorWarning.foreground"],
                        fontSize = 12.sp,
                    )
                }
                Row {
                    TextAction(R.string.remove_shortcut, enabled = now != null) { use(null) }
                    if (command.isOwn) TextAction(R.string.setting_reset) { use(command.usual) }
                }
            }
        },
        confirmButton = { TextAction(R.string.save, enabled = isPossible) { use(wanted) } },
        dismissButton = { TextAction(R.string.cancel, onClick = onClose) },
    )
}

@Composable
private fun ModifierKey(label: String, isOn: Boolean, onChange: (Boolean) -> Unit) {
    val colors = LaceTheme.colors
    Text(
        text = label,
        modifier = Modifier
            .background(
                colors[if (isOn) "button.background" else "button.secondaryBackground"],
                MaterialTheme.shapes.small,
            )
            .toggleable(isOn, role = Role.Checkbox, onValueChange = onChange)
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        color = colors[if (isOn) "button.foreground" else "button.secondaryForeground"],
    )
}
