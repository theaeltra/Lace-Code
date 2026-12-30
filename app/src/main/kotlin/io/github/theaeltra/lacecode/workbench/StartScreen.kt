package io.github.theaeltra.lacecode.workbench

import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.visibleProse
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.theme.GAP
import io.github.theaeltra.lacecode.theme.LaceTheme
import io.github.theaeltra.lacecode.theme.card
import io.github.theaeltra.lacecode.theme.screenBrush

@Composable
internal fun StartScreen(workbench: Workbench) {
    val colors = LaceTheme.colors
    val state = workbench.state
    var isMenuOpen by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(GAP).card("editor.background").background(screenBrush())) {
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
                    Text(stringResource(R.string.app_name), color = colors["foreground"], fontSize = 28.sp, lineHeight = 36.sp)
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val isReady = state.home != null
                        StartAction(Codicon.FolderOpened, R.string.open_folder, isReady, isMain = true) {
                            workbench.openBrowser()
                        }
                        StartAction(Codicon.NewFolder, R.string.new_project, isReady) { workbench.newProject() }
                        StartAction(Codicon.SourceControl, R.string.clone_repository, isReady) {
                            workbench.isCloneOpen = true
                        }
                        PanelButton(R.string.connect_to_server) { workbench.isServersOpen = true }
                        workbench.server?.let { server ->
                            PanelButton(R.string.close_server) { workbench.servers.switchTo(null) }
                            Text(
                                text = stringResource(R.string.ssh_title, visibleProse(server)),
                                color = colors["descriptionForeground"],
                                fontSize = 14.sp,
                            )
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

@Composable
private fun StartAction(
    icon: Codicon,
    @StringRes label: Int,
    isEnabled: Boolean,
    isMain: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = LaceTheme.colors
    val text = colors[if (isMain) "button.foreground" else "button.secondaryForeground"]
    val shape = MaterialTheme.shapes.medium
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (isEnabled) 1f else 0.5f)
            .clip(shape)
            .background(colors[if (isMain) "button.background" else "button.secondaryBackground"])
            .border(1.dp, colors["contrastBorder"], shape)
            .clickable(enabled = isEnabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(icon, size = 20.dp, color = text)
        Text(stringResource(label), color = text)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Recent(root: HostPath, home: HostPath?, onClick: () -> Unit, onRemove: () -> Unit) {
    var isMenuOpen by remember { mutableStateOf(false) }
    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp)
                .clip(MaterialTheme.shapes.small)
                .combinedClickable(
                    onLongClickLabel = stringResource(R.string.more),
                    onLongClick = { isMenuOpen = true },
                    onClick = onClick,
                )
                .heightIn(min = 56.dp)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Glyph(Codicon.Folder, size = 20.dp)
            Column(Modifier.weight(1f)) {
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
        }
        Menu(isMenuOpen, onClose = { isMenuOpen = false }) {
            MenuEntry(R.string.remove_recent) {
                isMenuOpen = false
                onRemove()
            }
        }
    }
}
