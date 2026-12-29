package io.github.theaeltra.lacecode.workbench

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.theme.LaceTheme

/** The panels of extensions, one below the other. */
@Composable
internal fun ExtensionViewsPane(host: ExtensionHost?, list: LazyListState, modifier: Modifier) {
    val closed = remember(host) { mutableStateMapOf<String, Boolean>() }
    Column(modifier.fillMaxHeight().background(LaceTheme.colors["sideBar.background"])) {
        Text(
            text = stringResource(R.string.extension_views).uppercase(),
            modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp),
            color = LaceTheme.colors["sideBarTitle.foreground"],
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
        )
        val views = host?.trees?.views.orEmpty()
        if (host == null || views.isEmpty()) {
            Text(
                text = stringResource(R.string.no_extension_views),
                modifier = Modifier.padding(16.dp),
                color = LaceTheme.colors["descriptionForeground"],
            )
            return@Column
        }
        for (view in views) {
            if (view.id !in closed) LaunchedEffect(host, view.id) { host.trees.load(view.id) }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list, contentPadding = PaddingValues(bottom = 48.dp)) {
            for (view in views) {
                val isClosed = view.id in closed
                item(key = view.id) {
                    ViewHeader(host, view, isClosed) {
                        if (isClosed) closed.remove(view.id) else closed[view.id] = true
                    }
                }
                if (!isClosed) content(host, view)
            }
        }
    }
}

private fun LazyListScope.content(host: ExtensionHost, view: TreeView) {
    val problem = host.trees.problems[view.id]
    val lines = host.trees.lines(view.id)
    val note = problem ?: view.message
    if (note != null) item(key = "${view.id} note") { Remark(note, isProblem = problem != null) }
    if (lines.isEmpty() && note == null) {
        item(key = "${view.id} empty") {
            Remark(stringResource(if (host.trees.isLoaded(view.id)) R.string.nothing_here else R.string.loading))
        }
    }
    items(lines, key = { "${view.id} ${it.place}" }) { line -> EntryRow(host, view, line) }
}

@Composable
private fun Remark(text: String, isProblem: Boolean = false) {
    Text(
        text = text,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        color = LaceTheme.colors[if (isProblem) "errorForeground" else "descriptionForeground"],
    )
}

@Composable
private fun ViewHeader(host: ExtensionHost, view: TreeView, isClosed: Boolean, onToggle: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onToggle).padding(start = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(if (isClosed) Codicon.ChevronRight else Codicon.ChevronDown)
        val group = view.container?.takeIf { it != view.name }
        val badge = view.badge?.let { " ($it)" }.orEmpty()
        Text(
            text = listOfNotNull(group, view.name).joinToString(": ") + badge,
            modifier = Modifier.weight(1f).padding(start = 4.dp),
            color = LaceTheme.colors["sideBarTitle.foreground"],
            fontWeight = FontWeight.Medium,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        IconAction(Codicon.Refresh, R.string.refresh_view, width = 40.dp) { host.trees.reload(view.id) }
        IconAction(Codicon.More, R.string.more, width = 40.dp) { host.openMenu("view/title", view.name, view = view.id) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EntryRow(host: ExtensionHost, view: TreeView, line: TreeLine) {
    val entry = line.entry
    val colors = LaceTheme.colors
    val openMenu = { host.openMenu("view/item/context", entry.label, view = view.id, item = entry.id) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onLongClick = openMenu.takeIf { entry.hasMenu }) {
                host.trees.select(view.id, line)
                val command = entry.command
                if (command != null) host.run(command) else if (entry.hasChildren) host.trees.toggle(view.id, line)
            }
            .heightIn(min = 40.dp)
            .padding(start = 8.dp + 12.dp * line.depth, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (entry.hasChildren) {
            Box(Modifier.clickable(role = Role.Button) { host.trees.toggle(view.id, line) }.padding(vertical = 12.dp)) {
                Glyph(if (line.isOpen) Codicon.ChevronDown else Codicon.ChevronRight)
            }
        } else {
            Spacer(Modifier.width(16.dp))
        }
        if (entry.path != null) {
            Box(Modifier.padding(start = 4.dp)) {
                FileIcon(entry.path.name, isFolder = entry.hasChildren, isExpanded = line.isOpen)
            }
        }
        Text(
            text = buildAnnotatedString {
                append(entry.label)
                if (entry.description != null) {
                    withStyle(SpanStyle(colors["descriptionForeground"], fontSize = 12.sp)) {
                        append("  ${entry.description}")
                    }
                }
            },
            modifier = Modifier.weight(1f).padding(start = 6.dp),
            color = colors["foreground"],
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
