package io.github.theaeltra.lacecode.workbench

import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.BuildConfig
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.visibleProse
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.theme.LaceTheme
import kotlinx.coroutines.delay

@Composable
internal fun PanelButton(
    @StringRes label: Int,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp),
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
        border = LaceTheme.colors["contrastBorder"].takeIf { it.alpha > 0 }?.let { BorderStroke(1.dp, it) },
    ) {
        Text(stringResource(label))
    }
}

/** The name of a new or renamed item, typed in place. */
@Composable
internal fun NameField(
    input: NameInput,
    onSubmit: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LaceTheme.colors
    val focus = remember(input) { FocusRequester() }
    LaunchedEffect(input) { focus.requestFocus() }
    val label = stringResource(
        when (input.kind) {
            NameKind.NewFile -> R.string.new_file
            NameKind.NewFolder -> R.string.new_folder
            NameKind.NewProject -> R.string.project_name
            NameKind.Rename -> R.string.rename
        },
    )

    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicTextField(
                value = input.text,
                onValueChange = {
                    if (it.text != input.text.text) input.error = null
                    input.text = it
                },
                modifier = Modifier
                    .weight(1f)
                    .border(
                        width = 1.dp,
                        color = colors[if (input.error == null) "focusBorder" else "errorForeground"],
                        shape = MaterialTheme.shapes.small,
                    )
                    .background(colors["input.background"], MaterialTheme.shapes.small)
                    .padding(horizontal = 8.dp, vertical = 8.dp)
                    .focusRequester(focus)
                    .semantics { contentDescription = label },
                readOnly = input.isBusy,
                textStyle = TextStyle(color = colors["input.foreground"], fontSize = 14.sp),
                cursorBrush = SolidColor(colors["editorCursor.foreground"]),
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { onSubmit() }),
            )
            IconAction(Codicon.Close, R.string.cancel, width = 40.dp, onClick = onCancel)
        }
        input.error?.let {
            Text(
                text = it.text(),
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                color = colors["errorForeground"],
                fontSize = 12.sp,
            )
        }
    }
}

/** Says that the connection is gone. Short gaps are not worth a message. */
@Composable
internal fun ConnectionBanner(workbench: Workbench) {
    if (workbench.isConnected) return
    var isShown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(1_000)
        isShown = true
    }
    if (!isShown) return

    val isConnecting = workbench.isConnecting
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(LaceTheme.colors["inputValidation.warningBackground"])
            .heightIn(min = 48.dp)
            .padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = when (val server = workbench.server) {
                null -> stringResource(if (isConnecting) R.string.connecting else R.string.not_connected)
                else -> stringResource(
                    if (isConnecting) R.string.ssh_connecting else R.string.ssh_not_connected,
                    visibleProse(server),
                )
            },
            modifier = Modifier.weight(1f),
            color = LaceTheme.colors["foreground"],
        )
        if (!isConnecting) TextAction(R.string.try_again) { workbench.host.connect() }
        TextAction(R.string.details) { workbench.page = Page.Connection }
    }
}

/** A host with running terminals stays when the app is updated, and does not know what is new. */
@Composable
internal fun OldHostBanner(workbench: Workbench, mayHide: Boolean = true) {
    val host = workbench.oldHost ?: return
    if (mayHide && host.pid == workbench.keptHost) return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(LaceTheme.colors["inputValidation.warningBackground"])
            .padding(start = 16.dp, top = 8.dp),
    ) {
        Text(
            text = stringResource(R.string.host_is_older, host.version, BuildConfig.VERSION_NAME),
            modifier = Modifier.padding(end = 16.dp),
            color = LaceTheme.colors["foreground"],
        )
        Row(modifier = Modifier.align(Alignment.End)) {
            if (mayHide) TextAction(R.string.not_now) { workbench.keptHost = host.pid }
            TextAction(R.string.update_host) { workbench.host.updateHost() }
        }
    }
}

/** Shown until the user copies the project or accepts the limits. */
@Composable
internal fun SharedStorageBanner(workbench: Workbench, root: HostPath) {
    val home = workbench.state.home ?: return
    if (root in workbench.state.accepted || !isOnSharedStorage(root, home)) return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(LaceTheme.colors["inputValidation.warningBackground"])
            .padding(start = 16.dp, top = 8.dp),
    ) {
        Text(
            text = stringResource(R.string.shared_storage_limits),
            modifier = Modifier.padding(end = 16.dp),
            color = LaceTheme.colors["foreground"],
        )
        Row(modifier = Modifier.align(Alignment.End)) {
            TextAction(R.string.keep_here) { workbench.acceptSharedStorage(root) }
            TextAction(R.string.copy_to_termux) { workbench.transfers.copyToTermux(root) }
        }
    }
}

/** Shown until the user decides whether tools may work in this folder. */
@Composable
internal fun TrustBanner(workbench: Workbench, root: HostPath) {
    if (workbench.state.trusts(root) || root in workbench.state.restricted) return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(LaceTheme.colors["inputValidation.warningBackground"])
            .padding(start = 16.dp, top = 8.dp),
    ) {
        Text(
            text = stringResource(R.string.git_is_off),
            modifier = Modifier.padding(end = 16.dp),
            color = LaceTheme.colors["foreground"],
        )
        Row(modifier = Modifier.align(Alignment.End)) {
            TextAction(R.string.not_now) { workbench.keepRestricted(root) }
            TextAction(R.string.choose_trust) { workbench.isTrustOpen = true }
        }
    }
}

@Composable
internal fun Modifier.floating() = this
    .fillMaxWidth()
    .padding(8.dp)
    .border(1.dp, LaceTheme.colors["notifications.border"], MaterialTheme.shapes.small)
    .background(LaceTheme.colors["notifications.background"], MaterialTheme.shapes.small)
    .padding(start = 16.dp)

/** A running import or export. Quick ones never show up here. */
@Composable
internal fun TransferBar(transfers: Transfers, modifier: Modifier = Modifier) {
    val transfer = transfers.current ?: return
    var isShown by remember(transfer) { mutableStateOf(false) }
    var bytes by remember(transfer) { mutableLongStateOf(0L) }
    LaunchedEffect(transfer) {
        delay(1_000)
        isShown = true
        while (true) {
            bytes = transfer.bytes.get()
            delay(250)
        }
    }
    if (!isShown) return

    val size = Formatter.formatShortFileSize(LocalContext.current, bytes)
    Row(modifier.floating().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = transfer.note ?: stringResource(transfer.label, size),
            modifier = Modifier.weight(1f),
            color = LaceTheme.colors["foreground"],
            maxLines = 2,
        )
        if (transfer.canCancel) TextAction(R.string.cancel) { transfer.job?.cancel() }
    }
}

@Composable
internal fun NoticeBar(notices: Notices, modifier: Modifier = Modifier) {
    val notice = notices.current ?: return
    LaunchedEffect(notice) {
        delay(8_000)
        notices.dismiss(notice)
    }
    Row(modifier.floating(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = notice.message.text(),
            modifier = Modifier.weight(1f).padding(vertical = 8.dp),
            color = LaceTheme.colors["foreground"],
        )
        notice.action?.let { action ->
            TextAction(action.label) {
                notices.dismiss(notice)
                action.run()
            }
        }
        IconAction(Codicon.Close, R.string.close) { notices.dismiss(notice) }
    }
}
