package io.github.theaeltra.lacecode.workbench

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.COPILOT
import io.github.theaeltra.lacecode.agent.KNOWN_SERVICES
import io.github.theaeltra.lacecode.agent.ModelService
import io.github.theaeltra.lacecode.agent.serviceAddress
import io.github.theaeltra.lacecode.theme.LaceTheme
import java.util.UUID
import kotlinx.coroutines.launch

/** The user's keys for the built-in agent. A stored key is never shown again. */
@Composable
internal fun ServicesDialog(workbench: Workbench) {
    val close = { workbench.isKeysOpen = false }
    workbench.editedService?.let { service ->
        ServiceForm(workbench.services, service) { workbench.editedService = null }
        return
    }
    val services = workbench.services
    val own = services.all.filter { service ->
        service.id != COPILOT.id && KNOWN_SERVICES.none { it.service.id == service.id }
    }
    CardDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.api_keys)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (services.isDamaged) {
                    Text(stringResource(R.string.keys_are_lost), color = LaceTheme.colors["errorForeground"])
                }
                val hasCopilot = workbench.copilot.account != null
                ServiceRow(COPILOT.name, if (hasCopilot) R.string.signed_in else R.string.not_signed_in) {
                    close()
                    workbench.isCopilotOpen = true
                }
                for (known in KNOWN_SERVICES) {
                    val stored = services.all.firstOrNull { it.id == known.service.id }
                    ServiceRow(known.service.name, keyState(stored)) {
                        workbench.editedService = stored ?: known.service
                    }
                }
                for (service in own) ServiceRow(service.name, keyState(service)) { workbench.editedService = service }
                TextAction(R.string.add_service) { workbench.editedService = newService() }
                Hint(R.string.api_keys_help)
            }
        },
        dismissButton = { TextAction(R.string.close, onClick = close) },
    )
}

/** A service that the user describes himself. */
internal fun newService() = ModelService("own-" + UUID.randomUUID().toString().take(8), "", "completions", "")

@StringRes
private fun keyState(service: ModelService?) = if (service?.key != null) R.string.key_is_stored else R.string.no_key

@Composable
private fun ServiceRow(name: String, @StringRes state: Int, onOpen: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onOpen)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(name, Modifier.weight(1f))
        Text(
            text = stringResource(state),
            color = LaceTheme.colors["descriptionForeground"],
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun ServiceForm(services: ModelServices, service: ModelService, onDone: () -> Unit) {
    val known = KNOWN_SERVICES.firstOrNull { it.service.id == service.id }
    val isStored = services.all.any { it.id == service.id }
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(service.name) }
    var url by remember { mutableStateOf(service.url) }
    var model by remember { mutableStateOf(service.model.orEmpty()) }
    var key by remember { mutableStateOf("") }
    var isBusy by remember { mutableStateOf(false) }
    var hasFailed by remember { mutableStateOf(false) }
    val address = serviceAddress(url)
    // A stored key only goes to the address that it was entered for.
    val kept = service.key.takeIf { address == service.url }
    val result = address?.takeIf { name.isNotBlank() }?.let {
        service.copy(
            name = name.trim(),
            url = it,
            key = key.trim().ifEmpty { null } ?: kept,
            model = model.trim().ifEmpty { null },
        )
    }
    val apply = { work: suspend () -> Boolean ->
        isBusy = true
        scope.launch {
            val isDone = work()
            isBusy = false
            hasFailed = !isDone
            if (isDone) onDone()
        }
        Unit
    }
    CardDialog(
        onDismissRequest = onDone,
        title = { Text(known?.service?.name ?: stringResource(R.string.other_service)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (known == null) {
                    Text(stringResource(R.string.service_name))
                    CodeField(name, R.string.service_name, maxLines = 1) { name = it.replace("\n", "") }
                    Text(stringResource(R.string.service_address))
                    CodeField(url, R.string.service_address, maxLines = 3) { url = it.replace("\n", "") }
                    Hint(R.string.service_address_help)
                    Text(stringResource(R.string.service_model))
                    CodeField(model, R.string.service_model, maxLines = 1) { model = it.replace("\n", "") }
                    Hint(R.string.service_model_help)
                }
                Text(stringResource(R.string.api_key))
                KeyField(key, R.string.api_key) { key = it.replace("\n", "") }
                if (known != null) {
                    Text(
                        text = stringResource(R.string.key_page, known.keyPage),
                        color = LaceTheme.colors["descriptionForeground"],
                        fontSize = 12.sp,
                    )
                }
                if (kept != null) Hint(R.string.key_stays)
                if (hasFailed) {
                    Text(stringResource(R.string.could_not_store_key), color = LaceTheme.colors["errorForeground"])
                }
            }
        },
        confirmButton = {
            val canSave = result != null && !isBusy && (known == null || result.key != null)
            TextAction(R.string.save, enabled = canSave) { result?.let { apply { services.save(it) } } }
        },
        dismissButton = {
            Row {
                if (isStored) {
                    TextAction(R.string.delete, enabled = !isBusy) { apply { services.remove(service.id) } }
                }
                TextAction(R.string.cancel, onClick = onDone)
            }
        },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
    )
}

/** Hides what is typed, and keeps keyboards from learning it. */
@Composable
private fun KeyField(value: String, @StringRes label: Int, onChange: (String) -> Unit) {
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
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Password,
        ),
    )
}
