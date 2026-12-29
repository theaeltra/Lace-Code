package io.github.theaeltra.lacecode.workbench

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.theme.LaceTheme

@Composable
internal fun FolderBrowserScreen(workbench: Workbench, browser: FolderBrowser) {
    val colors = LaceTheme.colors
    BackHandler { if (browser.input != null) browser.cancelInput() else workbench.closeBrowser() }
    Column(Modifier.fillMaxSize().background(colors["editor.background"])) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconAction(Codicon.Close, R.string.close) { workbench.closeBrowser() }
            Text(stringResource(browser.title), color = colors["foreground"], fontSize = 16.sp)
        }
        ConnectionBanner(workbench)
        Parts(browser)
        Pins(browser)
        HorizontalDivider(color = colors["sideBar.border"])
        Box(Modifier.fillMaxWidth().weight(1f)) { Entries(browser) }
        HorizontalDivider(color = colors["sideBar.border"])
        browser.input?.let {
            NameField(it, browser::submitInput, browser::cancelInput, Modifier.padding(start = 16.dp, top = 8.dp))
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            val isReady = browser.contents is Contents.Loaded
            TextAction(R.string.new_folder, enabled = isReady) { browser.startNewFolder() }
            PanelButton(browser.confirm, enabled = isReady) { browser.choose() }
        }
    }
}

@Composable
private fun Parts(browser: FolderBrowser) {
    val parts = browser.parts()
    val scroll = rememberScrollState()
    LaunchedEffect(browser.path, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        parts.forEachIndexed { index, part ->
            if (index > 0) Glyph(Codicon.ChevronRight, color = LaceTheme.colors["descriptionForeground"])
            Box(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .clickable { browser.go(part) }
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (part == browser.home) "~" else HostText.display(part.name).ifEmpty { "/" },
                    color = LaceTheme.colors[
                        if (index == parts.lastIndex) "foreground" else "descriptionForeground",
                    ],
                )
            }
        }
    }
}

@Composable
private fun Pins(browser: FolderBrowser) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp)) {
        Pin(Codicon.Home, stringResource(R.string.home)) { browser.go(browser.home) }
        Pin(Codicon.Device, stringResource(R.string.shared_storage)) { browser.go(browser.shared) }
        Pin(Codicon.Folder, browser.projects.name) { browser.go(browser.projects) }
    }
}

@Composable
private fun Pin(icon: Codicon, label: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(icon)
        Text(label, color = LaceTheme.colors["textLink.foreground"])
    }
}

@Composable
private fun Entries(browser: FolderBrowser) {
    val colors = LaceTheme.colors
    when (val contents = browser.contents) {
        Contents.Loading -> Centered { Loading() }
        is Contents.Failed -> Centered {
            Text(contents.message.text(), color = colors["foreground"])
            PanelButton(R.string.try_again) { browser.refresh() }
        }
        // Each folder starts at its top.
        is Contents.Loaded -> key(browser.path.text) {
            LazyColumn(Modifier.fillMaxSize()) {
                if (browser.path.parent != null) {
                    item { Entry(Codicon.Folder, "..", isFolder = true) { browser.goUp() } }
                }
                items(contents.entries, key = { it.name }) { entry ->
                    Entry(
                        icon = null,
                        name = HostText.display(entry.name),
                        isFolder = entry.isFolder,
                    ) { browser.go(browser.path.child(entry.name)) }
                }
                if (contents.truncated) {
                    item {
                        Text(
                            text = stringResource(R.string.list_truncated),
                            modifier = Modifier.padding(16.dp),
                            color = colors["descriptionForeground"],
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Centered(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) { content() }
}

@Composable
private fun Entry(icon: Codicon?, name: String, isFolder: Boolean, onOpen: () -> Unit) {
    val alpha = if (isFolder) 1f else 0.5f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(enabled = isFolder, onClick = onOpen)
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon == null) {
            FileIcon(name, isFolder = isFolder, alpha = alpha)
        } else {
            Glyph(icon, color = LaceTheme.colors["icon.foreground"].copy(alpha = alpha))
        }
        Text(
            text = name,
            color = LaceTheme.colors["foreground"].copy(alpha = alpha),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
