package io.github.theaeltra.lacecode.workbench

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.settings.Control
import io.github.theaeltra.lacecode.settings.Setting
import io.github.theaeltra.lacecode.settings.Settings
import io.github.theaeltra.lacecode.theme.LaceTheme

/** A page over the whole screen with a title. Notices are shown here too, because the workbench is not drawn. */
@Composable
internal fun PageFrame(
    workbench: Workbench,
    @StringRes title: Int,
    onBack: () -> Unit = workbench::leavePage,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable () -> Unit,
) {
    val colors = LaceTheme.colors
    Column(Modifier.fillMaxSize().background(colors["editor.background"]).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            IconAction(Codicon.ArrowLeft, R.string.back, onClick = onBack)
            Text(
                text = stringResource(title),
                modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
                color = colors["foreground"],
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            actions()
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            content()
            NoticeBar(workbench.notices, Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
internal fun SettingsScreen(workbench: Workbench) {
    val settings = workbench.settings
    var query by remember { mutableStateOf(TextFieldValue()) }
    var asked by remember { mutableStateOf<Setting<*>?>(null) }
    val resources = LocalResources.current
    val words = query.text.split(' ').filter(String::isNotEmpty)
    val found = Settings.all.filter { setting ->
        val text = "${resources.getString(setting.title)} ${resources.getString(setting.description)} ${setting.key}"
        words.all { text.contains(it, ignoreCase = true) }
    }
    PageFrame(
        workbench,
        R.string.settings,
        actions = {
            TextAction(R.string.keyboard_shortcuts) { workbench.openPage(Page.Shortcuts) }
            TextAction(R.string.settings_file) { workbench.openPage(Page.SettingsFile) }
        },
    ) {
        Column(Modifier.fillMaxSize()) {
            QueryField(
                value = query,
                label = R.string.search_settings,
                onValueChange = { query = it },
                onEnter = {},
                onKey = { false },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                isWrong = false,
            )
            LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(bottom = 64.dp)) {
                settings.problem?.let { problem ->
                    item(key = "problem") {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                            Text(
                                text = stringResource(R.string.settings_are_broken),
                                color = LaceTheme.colors["errorForeground"],
                            )
                            Text(problem, color = LaceTheme.colors["descriptionForeground"], fontSize = 12.sp)
                        }
                    }
                }
                if (found.isEmpty()) {
                    item(key = "none") {
                        Text(
                            text = stringResource(R.string.no_settings),
                            modifier = Modifier.padding(16.dp),
                            color = LaceTheme.colors["descriptionForeground"],
                        )
                    }
                }
                for ((group, members) in found.groupBy { it.group }) {
                    item(key = group.name) {
                        Text(
                            text = stringResource(group.title).uppercase(),
                            modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 4.dp),
                            color = LaceTheme.colors["descriptionForeground"],
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    items(members, key = { it.key }) { SettingRow(workbench, it, onAsk = { asked = it }) }
                }
            }
        }
    }
    asked?.let { setting ->
        val close = { asked = null }
        val set = { value: Any ->
            settings.set(setting, value)
            close()
        }
        val value = settings.values[setting].toString()
        when (val control = setting.control) {
            is Control.Choice -> Picker(setting.title, control.values.map { it to it }, value, set, close)
            Control.ColorTheme ->
                Picker(setting.title, workbench.themes.entries.map { it.id to it.label }, value, set, close)
            Control.IconTheme -> {
                val own = "" to stringResource(R.string.own_icons)
                Picker(setting.title, listOf(own) + iconThemes(workbench), value, set, close)
            }
            else -> TextDialog(setting.title, value, set, close)
        }
    }
}

private fun iconThemes(workbench: Workbench) = workbench.iconThemes.entries.map { it.id to it.label }

@Composable
private fun SettingRow(workbench: Workbench, setting: Setting<*>, onAsk: () -> Unit) {
    val colors = LaceTheme.colors
    val settings = workbench.settings
    val value: Any = settings.values[setting]
    val control = setting.control
    val behavior = when (control) {
        Control.Switch ->
            Modifier.toggleable(value == true, role = Role.Switch) { settings.set(setting, it) }
        is Control.Number -> Modifier
        else -> Modifier.clickable(role = Role.Button, onClick = onAsk)
    }
    Row(
        modifier = Modifier.fillMaxWidth().then(behavior).heightIn(min = 56.dp).padding(16.dp, 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(setting.title), color = colors["foreground"])
            Text(stringResource(setting.description), color = colors["descriptionForeground"], fontSize = 12.sp)
            shownValue(workbench, control, value)?.let {
                Text(it, color = colors["textLink.foreground"], maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (settings.values.isFromProject(setting)) Hint(R.string.setting_from_project)
            if (settings.values.isWrong(setting)) {
                Text(stringResource(R.string.setting_is_wrong), color = colors["errorForeground"], fontSize = 12.sp)
            }
        }
        if (settings.values.isSet(setting)) {
            IconAction(Codicon.Discard, R.string.setting_reset, width = 40.dp) { settings.set(setting, null) }
        }
        when (control) {
            Control.Switch -> Switch(checked = value == true, onCheckedChange = null)
            is Control.Number -> Stepper(control, (value as Number).toFloat()) { settings.set(setting, it) }
            else -> Unit
        }
    }
}

@Composable
private fun shownValue(workbench: Workbench, control: Control, value: Any): String? = when (control) {
    Control.Switch, is Control.Number -> null
    Control.ColorTheme -> workbench.themes.entries.find { it.id == value }?.label ?: value.toString()
    Control.IconTheme ->
        if (value == "") {
            stringResource(R.string.own_icons)
        } else {
            workbench.iconThemes.entries.find { it.id == value }?.label ?: value.toString()
        }
    is Control.Choice, Control.Text -> value.toString()
}

@Composable
private fun Stepper(control: Control.Number, value: Float, onChange: (Number) -> Unit) {
    val change = { by: Float ->
        val next = (value + by).coerceIn(control.range)
        onChange(if (next % 1f == 0f) next.toInt() else next)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconAction(Codicon.Remove, R.string.setting_less, width = 40.dp, enabled = value > control.range.start) {
            change(-control.step)
        }
        Text(
            text = if (value % 1f == 0f) value.toInt().toString() else value.toString(),
            color = LaceTheme.colors["foreground"],
        )
        IconAction(Codicon.Add, R.string.setting_more, width = 40.dp, enabled = value < control.range.endInclusive) {
            change(control.step)
        }
    }
}

@Composable
private fun Picker(
    @StringRes title: Int,
    choices: List<Pair<String, String>>,
    chosen: String,
    onChoose: (Any) -> Unit,
    onClose: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(title)) },
        text = {
            LazyColumn {
                items(choices, key = { it.first }) { (id, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(id == chosen, role = Role.RadioButton) { onChoose(id) }
                            .heightIn(min = 48.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(16.dp)) { if (id == chosen) Glyph(Codicon.Check) }
                        Text(label, Modifier.weight(1f))
                    }
                }
            }
        },
        confirmButton = { TextAction(R.string.cancel, onClick = onClose) },
    )
}

@Composable
private fun TextDialog(@StringRes title: Int, value: String, onSave: (Any) -> Unit, onClose: () -> Unit) {
    var text by remember { mutableStateOf(value) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(title)) },
        text = { CodeField(text, title, maxLines = 6) { text = it } },
        confirmButton = { TextAction(R.string.save, enabled = text.isNotBlank()) { onSave(text.trim()) } },
        dismissButton = { TextAction(R.string.cancel, onClick = onClose) },
    )
}
