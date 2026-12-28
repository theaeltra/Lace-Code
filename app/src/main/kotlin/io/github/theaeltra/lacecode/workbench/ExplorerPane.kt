package io.github.theaeltra.lacecode.workbench

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.theme.LaceTheme

private val ItemMenu = listOf(
    "explorer.newFile",
    "explorer.newFolder",
    "renameFile",
    "lace.duplicateFile",
    "filesExplorer.cut",
    "filesExplorer.copy",
    "filesExplorer.paste",
    "deleteFile",
    "lace.copySelectedPath",
    "lace.copySelectedRelativePath",
)

@Composable
internal fun ActivityBar(workbench: Workbench) {
    var isMenuOpen by remember { mutableStateOf(false) }
    val border = LaceTheme.colors["activityBar.border"]
    val isExplorerShown = if (workbench.isWide) workbench.isSideBarVisible else true
    Column(
        modifier = Modifier
            .width(48.dp)
            .fillMaxHeight()
            .background(LaceTheme.colors["activityBar.background"])
            .drawBehind {
                val thin = 1.dp.toPx()
                drawRect(border, Offset(size.width - thin, 0f), Size(thin, size.height))
            },
    ) {
        IconAction(
            icon = Codicon.Files,
            label = R.string.explorer,
            color = LaceTheme.colors[
                if (isExplorerShown) "activityBar.foreground" else "activityBar.inactiveForeground",
            ],
        ) { workbench.toggleSideBar() }
        Spacer(Modifier.weight(1f))
        Box {
            IconAction(
                icon = Codicon.Gear,
                label = R.string.manage,
                color = LaceTheme.colors["activityBar.inactiveForeground"],
            ) { isMenuOpen = true }
            ManageMenu(workbench, isMenuOpen) { isMenuOpen = false }
        }
    }
}

@Composable
internal fun ManageMenu(workbench: Workbench, isOpen: Boolean, onClose: () -> Unit) {
    CommandMenu(
        workbench = workbench,
        isOpen = isOpen,
        onClose = onClose,
        ids = listOf(
            "workbench.action.showCommands",
            "lace.showConnection",
            "lace.testEditor",
            "lace.about",
        ),
    )
}

@Composable
internal fun ExplorerPane(
    workbench: Workbench,
    project: Project,
    list: LazyListState,
    modifier: Modifier = Modifier,
) {
    val explorer = project.explorer
    val rows = explorer.rows
    val input = explorer.input
    val selected = explorer.selected
    val doubleTap = remember(project) { DoubleTap() }
    val target = remember(rows, input, selected) {
        rows.indexOfFirst {
            if (input != null) it is TreeRow.Input else it is TreeRow.Item && it.path == selected
        }
    }
    LaunchedEffect(input, selected, target >= 0) {
        val isVisible = list.layoutInfo.visibleItemsInfo.any { it.index == target }
        if (target >= 0 && !isVisible) list.scrollToItem((target - 2).coerceAtLeast(0))
    }
    BackHandler(enabled = input != null) { explorer.cancelInput() }

    Column(modifier.fillMaxHeight().background(LaceTheme.colors["sideBar.background"])) {
        Text(
            text = stringResource(R.string.explorer).uppercase(),
            modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp),
            color = LaceTheme.colors["sideBarTitle.foreground"],
            fontSize = 11.sp,
        )
        ProjectRow(workbench, project)
        LazyColumn(
            state = list,
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(bottom = 80.dp),
        ) {
            items(rows, key = { it.key }) { row ->
                when (row) {
                    is TreeRow.Item -> ItemRow(
                        workbench = workbench,
                        row = row,
                        isSelected = row.path == selected,
                        onClick = {
                            explorer.selected = row.path
                            if (row.isFolder) {
                                explorer.toggle(row.path)
                            } else {
                                workbench.openFile(row.path, keep = doubleTap.tap(row.path))
                            }
                        },
                        onHold = { explorer.selected = row.path },
                    )
                    is TreeRow.Input -> NameField(
                        input = row.input,
                        onSubmit = explorer::submitInput,
                        onCancel = explorer::cancelInput,
                        modifier = Modifier.padding(start = indent(row.depth) + 16.dp),
                    )
                    is TreeRow.Note -> Text(
                        text = row.message.text(),
                        modifier = Modifier.padding(
                            start = indent(row.depth) + 20.dp,
                            top = 8.dp,
                            end = 8.dp,
                            bottom = 8.dp,
                        ),
                        color = LaceTheme.colors["descriptionForeground"],
                        fontSize = 12.sp,
                    )
                }
            }
        }
    }
}

private fun indent(depth: Int) = 8.dp + 12.dp * depth

@Composable
private fun ProjectRow(workbench: Workbench, project: Project) {
    var isMenuOpen by remember { mutableStateOf(false) }
    val explorer = project.explorer
    Row(
        modifier = Modifier.fillMaxWidth().height(48.dp).padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = HostText.display(project.name),
            modifier = Modifier.weight(1f),
            color = LaceTheme.colors["foreground"],
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        IconAction(Codicon.NewFile, R.string.new_file, width = 40.dp) {
            explorer.startNew(NameKind.NewFile, explorer.targetFolder())
        }
        IconAction(Codicon.NewFolder, R.string.new_folder, width = 40.dp) {
            explorer.startNew(NameKind.NewFolder, explorer.targetFolder())
        }
        IconAction(Codicon.Refresh, R.string.refresh_explorer, width = 40.dp) { explorer.refresh() }
        Box {
            IconAction(Codicon.More, R.string.more, width = 40.dp) { isMenuOpen = true }
            CommandMenu(
                workbench = workbench,
                isOpen = isMenuOpen,
                onClose = { isMenuOpen = false },
                ids = listOf(
                    "workbench.files.action.collapseExplorerFolders",
                    "filesExplorer.paste",
                    "workbench.action.files.openFolder",
                    "workbench.action.closeFolder",
                ),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ItemRow(
    workbench: Workbench,
    row: TreeRow.Item,
    isSelected: Boolean,
    onClick: () -> Unit,
    onHold: () -> Unit,
) {
    val colors = LaceTheme.colors
    var isMenuOpen by remember { mutableStateOf(false) }
    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 40.dp)
                .then(
                    if (isSelected) Modifier.background(colors["list.inactiveSelectionBackground"]) else Modifier,
                )
                .combinedClickable(
                    onLongClickLabel = stringResource(R.string.more),
                    onLongClick = {
                        onHold()
                        isMenuOpen = true
                    },
                    onClick = onClick,
                )
                .padding(start = indent(row.depth), end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            when {
                !row.isFolder -> Spacer(Modifier.size(16.dp))
                row.isExpanded -> Glyph(Codicon.ChevronDown, stringResource(R.string.folder_expanded))
                else -> Glyph(Codicon.ChevronRight, stringResource(R.string.folder_collapsed))
            }
            Glyph(
                when {
                    !row.isFolder -> fileIcon(row.name)
                    row.isExpanded -> Codicon.FolderOpened
                    else -> Codicon.Folder
                },
            )
            Text(
                text = HostText.display(row.name),
                modifier = Modifier.weight(1f).padding(start = 2.dp),
                color = colors["foreground"],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (row.isLink) {
                Glyph(Codicon.Link, stringResource(R.string.link), size = 12.dp, colors["descriptionForeground"])
            }
        }
        CommandMenu(workbench, isMenuOpen, onClose = { isMenuOpen = false }, ids = ItemMenu)
    }
}

internal fun fileIcon(name: String): Codicon = when (name.substringAfterLast('.', "").lowercase()) {
    "md", "markdown" -> Codicon.Markdown
    "png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "bmp", "mp3", "wav", "ogg", "mp4", "webm", "mkv" ->
        Codicon.FileMedia
    "rs", "kt", "kts", "java", "js", "mjs", "cjs", "jsx", "ts", "mts", "cts", "tsx", "py", "json", "jsonc", "toml",
    "yaml", "yml", "html", "htm", "css", "scss", "xml", "sh", "bash", "zsh", "c", "h", "cc", "cpp", "hpp", "go",
    "rb", "php", "lua", "dart", "swift", "sql", "vue", "svelte", "gradle",
    -> Codicon.FileCode
    else -> Codicon.File
}
