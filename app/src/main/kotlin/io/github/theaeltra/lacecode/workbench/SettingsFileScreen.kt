package io.github.theaeltra.lacecode.workbench

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.theme.LaceTheme

/** The text of settings.json. It is only stored when it can be read. */
@Composable
internal fun SettingsFileScreen(workbench: Workbench) {
    val colors = LaceTheme.colors
    val settings = workbench.settings
    var text by rememberSaveable { mutableStateOf(settings.text) }
    var problem by rememberSaveable { mutableStateOf(settings.problem) }
    var isAsking by rememberSaveable { mutableStateOf(false) }
    val isChanged = text != settings.text
    val save = {
        problem = settings.take(text)
        problem == null
    }
    val name = stringResource(R.string.settings_file)
    BackHandler(enabled = isChanged) { isAsking = true }
    PageFrame(
        workbench,
        R.string.settings_file,
        onBack = { if (isChanged) isAsking = true else workbench.leavePage() },
        actions = { TextAction(R.string.save, enabled = isChanged || problem != null) { save() } },
    ) {
        Column(Modifier.fillMaxSize()) {
            problem?.let {
                Text(
                    text = stringResource(R.string.settings_wrong, it),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    color = colors["errorForeground"],
                    fontSize = 12.sp,
                )
            }
            BasicTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(16.dp)
                    .semantics { contentDescription = name },
                textStyle = CodeStyle.copy(color = colors["editor.foreground"], fontSize = 13.sp, lineHeight = 20.sp),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                ),
                cursorBrush = SolidColor(colors["editorCursor.foreground"]),
            )
        }
    }
    if (isAsking) {
        AlertDialog(
            onDismissRequest = { isAsking = false },
            title = { Text(stringResource(R.string.unsaved_settings)) },
            confirmButton = {
                TextAction(R.string.save) {
                    isAsking = false
                    if (save()) workbench.leavePage()
                }
            },
            dismissButton = {
                Row {
                    TextAction(R.string.settings_discard) { workbench.leavePage() }
                    TextAction(R.string.cancel) { isAsking = false }
                }
            },
        )
    }
}
