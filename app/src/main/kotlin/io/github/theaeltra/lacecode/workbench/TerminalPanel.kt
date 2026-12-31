package io.github.theaeltra.lacecode.workbench

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.terminal.SessionEnd
import io.github.theaeltra.lacecode.terminal.TerminalSession
import io.github.theaeltra.lacecode.terminal.TerminalView
import io.github.theaeltra.lacecode.theme.LaceTheme

private const val SIGKILL = 9

@Composable
internal fun TerminalPanel(workbench: Workbench, terminals: Terminals, modifier: Modifier = Modifier) {
    val colors = LaceTheme.colors
    val session = terminals.active
    if (workbench.isConnected) LaunchedEffect(terminals) { terminals.watch() }
    Column(modifier.fillMaxWidth().background(colors["panel.background"])) {
        Header(workbench, terminals)
        session?.end?.let { EndBanner(terminals, session, it) }
        // Always present, so that switching tabs keeps the view and its keyboard.
        key(colors) {
            AndroidView(
                factory = { context -> TerminalView(context, colors) },
                modifier = Modifier.fillMaxWidth().weight(1f).clipToBounds(),
                onRelease = workbench::releaseTerminal,
                update = { workbench.showTerminal(it, session) },
            )
        }
    }
}

@Composable
private fun Header(workbench: Workbench, terminals: Terminals) {
    val list = rememberLazyListState()
    val activeIndex = terminals.sessions.indexOf(terminals.active)
    LaunchedEffect(activeIndex, terminals.sessions.size) {
        if (activeIndex >= 0) list.animateScrollToItem(activeIndex)
    }
    Row(
        modifier = Modifier.fillMaxWidth().height(40.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LazyRow(Modifier.weight(1f).fillMaxHeight(), state = list) {
            items(terminals.sessions, key = { it.id }) { session ->
                Tab(
                    session = session,
                    isActive = session === terminals.active,
                    onClick = { terminals.activate(session) },
                    onClose = { terminals.close(session) },
                )
            }
        }
        IconAction(Codicon.Add, R.string.new_terminal, width = 40.dp) { terminals.openNew() }
        IconAction(Codicon.Keyboard, R.string.show_keyboard, width = 40.dp) { workbench.showTerminalKeyboard() }
        val isFull = terminals.height == PanelHeight.Full
        IconAction(
            icon = if (isFull) Codicon.ChevronDown else Codicon.ChevronUp,
            label = if (isFull) R.string.make_panel_smaller else R.string.make_panel_larger,
            width = 40.dp,
        ) { terminals.height = if (isFull) PanelHeight.Half else PanelHeight.Full }
        IconAction(Codicon.Close, R.string.close_panel, width = 40.dp) { workbench.closePanel() }
    }
}

@Composable
private fun Tab(session: TerminalSession, isActive: Boolean, onClick: () -> Unit, onClose: () -> Unit) {
    val colors = LaceTheme.colors
    val line = colors["tab.activeBorderTop"]
    val name = session.name ?: stringResource(R.string.terminal)
    Row(
        modifier = Modifier
            .fillMaxHeight()
            .drawBehind {
                if (!isActive) return@drawBehind
                val inset = 12.dp.toPx()
                val thick = 2.dp.toPx()
                val start = Offset(inset, size.height - thick)
                drawRoundRect(line, start, Size(size.width - 2 * inset, thick), CornerRadius(thick / 2))
            }
            .clickable(role = Role.Tab, onClick = onClick)
            .semantics { selected = isActive }
            .padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = name,
            modifier = Modifier.widthIn(max = 120.dp),
            color = colors[if (isActive) "tab.activeForeground" else "tab.inactiveForeground"],
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (isActive && session.title.isNotBlank() && session.title != name) {
            Text(
                text = session.title,
                modifier = Modifier.widthIn(max = 120.dp),
                color = colors["descriptionForeground"],
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            modifier = Modifier
                .width(36.dp)
                .fillMaxHeight()
                .clickable(role = Role.Button, onClick = onClose),
            contentAlignment = Alignment.Center,
        ) {
            Glyph(Codicon.Close, stringResource(R.string.close_terminal, name))
        }
    }
}

@Composable
private fun EndBanner(terminals: Terminals, session: TerminalSession, end: SessionEnd) {
    val colors = LaceTheme.colors
    val text = when (end) {
        SessionEnd.Gone -> stringResource(R.string.terminal_is_gone)
        is SessionEnd.Exited -> when (val signal = end.signal) {
            null -> stringResource(R.string.terminal_exited, end.code ?: 0)
            SIGKILL -> stringResource(R.string.terminal_was_killed)
            else -> stringResource(R.string.terminal_was_stopped, signal)
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors["inputValidation.warningBackground"])
            .heightIn(min = 48.dp)
            .padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, Modifier.weight(1f).padding(vertical = 8.dp), color = colors["foreground"])
        val label = if (session.command == null) R.string.new_terminal else R.string.restart_task
        TextAction(label) { terminals.restart(session) }
    }
}
