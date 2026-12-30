package io.github.theaeltra.lacecode.workbench

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.visibleProse
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.theme.LaceTheme

@Composable
internal fun StartScreen(workbench: Workbench) {
    val colors = LaceTheme.colors
    val state = workbench.state
    var isMenuOpen by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().background(colors["editor.background"])) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Box {
                IconAction(Codicon.Gear, R.string.manage) { isMenuOpen = true }
                ManageMenu(workbench, isMenuOpen) { isMenuOpen = false }
            }
        }
        ConnectionBanner(workbench)
        LazyColumn(
            modifier = Modifier.weight(1f).widthIn(max = 600.dp).align(Alignment.CenterHorizontally),
        ) {
            item {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    Text(stringResource(R.string.app_name), color = colors["foreground"], fontSize = 28.sp)
                    workbench.server?.let {
                        Text(
                            text = stringResource(R.string.ssh_title, visibleProse(it)),
                            color = colors["descriptionForeground"],
                            fontSize = 14.sp,
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        PanelButton(R.string.open_folder, enabled = state.home != null) { workbench.openBrowser() }
                        PanelButton(R.string.new_project, enabled = state.home != null) { workbench.newProject() }
                        PanelButton(R.string.clone_repository, enabled = state.home != null) {
                            workbench.isCloneOpen = true
                        }
                        PanelButton(R.string.connect_to_server) { workbench.isServersOpen = true }
                        if (workbench.server != null) {
                            PanelButton(R.string.close_server) { workbench.servers.switchTo(null) }
                        }
                    }
                }
            }
            if (state.recents.isNotEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.recent),
                        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
                        color = colors["descriptionForeground"],
                    )
                }
            }
            items(state.recents, key = { it.text }) { root ->
                Recent(
                    root = root,
                    home = state.home,
                    onClick = { workbench.openFolder(root) },
                    onRemove = { workbench.forget(root) },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Recent(root: HostPath, home: HostPath?, onClick: () -> Unit, onRemove: () -> Unit) {
    var isMenuOpen by remember { mutableStateOf(false) }
    Box {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onLongClickLabel = stringResource(R.string.more),
                    onLongClick = { isMenuOpen = true },
                    onClick = onClick,
                )
                .heightIn(min = 56.dp)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = HostText.display(root.name),
                color = LaceTheme.colors["textLink.foreground"],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = root.display(home),
                color = LaceTheme.colors["descriptionForeground"],
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.StartEllipsis,
            )
        }
        DropdownMenu(expanded = isMenuOpen, onDismissRequest = { isMenuOpen = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.remove_recent)) },
                onClick = {
                    isMenuOpen = false
                    onRemove()
                },
            )
        }
    }
}
