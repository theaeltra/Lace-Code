package io.github.theaeltra.lacecode.workbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
    AlertDialog(
        onDismissRequest = close,
        title = { Text(COPILOT.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    code != null -> CodeText(code)
                    engine == null -> if (copilot.isBusy) Text(stringResource(R.string.copilot_checking))
                    !engine.isSupported -> Text(stringResource(R.string.copilot_unsupported))
                    !engine.isInstalled -> {
                        Text(stringResource(R.string.copilot_install_explained, engine.download / 1_000_000))
                        copilot.progress?.let { progress ->
                            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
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
                !engine.isInstalled -> TextAction(R.string.install, enabled = isFree) { copilot.install() }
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
private fun CodeText(code: DeviceCode) {
    Text(stringResource(R.string.enter_code_explained))
    SelectionContainer {
        Text(
            text = code.code,
            modifier = Modifier.fillMaxWidth(),
            color = LaceTheme.colors["foreground"],
            fontFamily = FontFamily.Monospace,
            fontSize = 26.sp,
            textAlign = TextAlign.Center,
        )
    }
    Hint(R.string.enter_code_waiting)
}
