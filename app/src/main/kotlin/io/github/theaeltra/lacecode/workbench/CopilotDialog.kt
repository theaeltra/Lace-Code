package io.github.theaeltra.lacecode.workbench

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.COPILOT
import io.github.theaeltra.lacecode.agent.DeviceCode
import io.github.theaeltra.lacecode.theme.LaceTheme

/** Leads from the download of GitHub's program to the sign-in, one step at a time. */
@Composable
internal fun CopilotDialog(workbench: Workbench) {
    val copilot = workbench.copilot
    val close = { workbench.isCopilotOpen = false }
    LaunchedEffect(copilot) { copilot.check() }
    val colors = LaceTheme.colors
    val engine = copilot.engine
    val code = copilot.code
    val account = copilot.account
    val isFree = !copilot.isBusy
    CardDialog(
        onDismissRequest = close,
        title = { Text(COPILOT.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    code != null -> CodeText(code)
                    engine == null -> if (copilot.isBusy) Text(stringResource(R.string.copilot_checking))
                    !engine.isSupported -> Text(stringResource(R.string.copilot_unsupported))
                    !engine.isInstalled -> {
                        val progress = copilot.progress
                        val size = engine.download / 1_000_000
                        if (progress == null) {
                            Text(stringResource(R.string.copilot_install_explained, size))
                        } else {
                            Installing(progress, size)
                        }
                    }
                    account == null || copilot.hasEnded -> {
                        if (account != null) Text(stringResource(R.string.sign_in_ended))
                        Text(stringResource(R.string.copilot_sign_in_explained))
                        Hint(R.string.copilot_plan_help)
                        TextAction(R.string.copilot_remove, enabled = isFree) { copilot.remove() }
                    }
                    else -> {
                        val name = account.account
                        Text(
                            if (name == null) stringResource(R.string.signed_in)
                            else stringResource(R.string.signed_in_as, name),
                        )
                        Hint(R.string.copilot_plan_help)
                        TextAction(R.string.sign_out, enabled = isFree) { copilot.signOut() }
                        TextAction(R.string.copilot_remove, enabled = isFree) { copilot.remove() }
                    }
                }
                copilot.trouble?.let { Text(it.text(), color = colors["errorForeground"]) }
            }
        },
        confirmButton = {
            when {
                code != null -> TextAction(R.string.copy_code_and_open) {
                    workbench.copyText(code.code)
                    workbench.transfers.system?.openLink(code.page)
                }
                engine == null -> TextAction(R.string.try_again, enabled = isFree) { copilot.check() }
                !engine.isSupported -> Unit
                !engine.isInstalled -> if (copilot.progress == null) {
                    TextAction(R.string.install, enabled = isFree) { copilot.install() }
                }
                account == null || copilot.hasEnded ->
                    TextAction(R.string.sign_in, enabled = isFree) { copilot.signIn() }
            }
        },
        dismissButton = {
            if (code != null || copilot.progress != null) {
                TextAction(R.string.cancel) { copilot.cancel() }
            } else {
                TextAction(R.string.close, onClick = close)
            }
        },
    )
}

@Composable
private fun Installing(progress: Float, size: Long) {
    val colors = LaceTheme.colors
    val shown by animateFloatAsState(progress, label = "progress")
    ShiningText(stringResource(R.string.copilot_installing))
    LinearProgressIndicator(
        progress = { shown },
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        color = colors["textLink.foreground"],
        trackColor = colors["descriptionForeground"].copy(alpha = 0.25f),
        gapSize = 0.dp,
        drawStopIndicator = {},
    )
    Text(
        text = stringResource(R.string.megabytes_of, (progress * size).toLong(), size),
        color = colors["descriptionForeground"],
        fontSize = 12.sp,
    )
}

@Composable
private fun CodeText(code: DeviceCode) {
    val colors = LaceTheme.colors
    val shape = MaterialTheme.shapes.medium
    Text(stringResource(R.string.enter_code_explained))
    SelectionContainer {
        Text(
            text = code.code,
            modifier = Modifier
                .fillMaxWidth()
                .background(colors["input.background"], shape)
                .border(1.dp, colors["input.border"], shape)
                .padding(vertical = 16.dp),
            color = colors["foreground"],
            fontFamily = FontFamily.Monospace,
            fontSize = 26.sp,
            textAlign = TextAlign.Center,
        )
    }
    ShiningText(stringResource(R.string.enter_code_waiting))
}
