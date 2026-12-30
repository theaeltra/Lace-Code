package io.github.theaeltra.lacecode.workbench

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.theme.LaceTheme
import io.github.theaeltra.lacecode.theme.barColor
import io.github.theaeltra.lacecode.theme.hasOutlines
import kotlin.math.roundToInt

private val ItemMenu = listOf(
    listOf("explorer.newFile", "explorer.newFolder", "explorer.upload", "lace.importFolder"),
    listOf("renameFile", "lace.duplicateFile", "lace.selectItems", "lace.moveTo"),
    listOf("filesExplorer.cut", "filesExplorer.copy", "filesExplorer.paste"),
    listOf("deleteFile"),
    listOf("lace.share", "explorer.download", "lace.copySelectedPath", "lace.copySelectedRelativePath"),
    listOf("lace.extensionActionsForFile"),
)

/** The height of an [IconAction]. */
private val ICON_SLOT = 48.dp
private const val MARK_MS = 120

private val SideViews = listOf(
    Triple(SideView.Explorer, Codicon.Files, R.string.explorer),
    Triple(SideView.Search, Codicon.Search, R.string.search),
    Triple(SideView.SourceControl, Codicon.SourceControl, R.string.source_control),
    Triple(SideView.Extensions, Codicon.Extensions, R.string.extensions),
    Triple(SideView.Panels, Codicon.Panels, R.string.extension_views),
)

@Composable
internal fun ActivityBar(workbench: Workbench) {
    var isMenuOpen by remember { mutableStateOf(false) }
    val isSideBarShown = if (workbench.isWide) workbench.isSideBarVisible else true
    val views = SideViews.filter { (view) ->
        // Only there while an extension has panels.
        view != SideView.Panels || !workbench.project?.extensionHost?.trees?.views.isNullOrEmpty()
    }
    val shown = views.indexOfFirst { it.first == workbench.sideView }
    Column(
        modifier = Modifier
            .width(48.dp)
            .fillMaxHeight()
            .background(barColor("activityBar.background"), MaterialTheme.shapes.medium)
            .viewMark(shown.coerceAtLeast(0), isSideBarShown && shown >= 0),
    ) {
        for ((view, icon, label) in views) {
            val isShown = isSideBarShown && workbench.sideView == view
            Box {
                IconAction(
                    icon = icon,
                    label = label,
                    color = LaceTheme.colors[
                        if (isShown) "activityBar.foreground" else "activityBar.inactiveForeground",
                    ],
                ) { workbench.toggleSideView(view) }
                val count = when (view) {
                    SideView.SourceControl -> workbench.project?.git?.changes.orEmpty().size
                    SideView.Extensions -> workbench.extensions.updates.size
                    else -> 0
                }
                if (count > 0) Badge(count, Modifier.align(Alignment.BottomEnd))
            }
        }
        Spacer(Modifier.weight(1f))
        Box {
            IconAction(
                icon = Codicon.Gear,
                label = R.string.manage,
                color = LaceTheme.colors["activityBar.inactiveForeground"],
            ) { isMenuOpen = true }
            // Beside the strip, so the icons stay in sight.
            ManageMenu(workbench, isMenuOpen, DpOffset(52.dp, ICON_SLOT)) { isMenuOpen = false }
        }
    }
}

/** The rounded mark behind the icon of the open view. It is there at once and only grows a little. */
@Composable
private fun Modifier.viewMark(index: Int, isVisible: Boolean): Modifier {
    val colors = LaceTheme.colors
    val accent = MaterialTheme.colorScheme.primary
    val outline = colors["focusBorder"]
    val growth = remember(index, isVisible) { Animatable(0.85f) }
    LaunchedEffect(growth) { growth.animateTo(1f, tween(MARK_MS)) }
    if (!isVisible) return this
    return drawBehind {
        val side = 40.dp.toPx() * growth.value
        val inset = (ICON_SLOT.toPx() - side) / 2
        val start = Offset(inset, ICON_SLOT.toPx() * index + inset)
        val mark = Size(side, side)
        val corner = CornerRadius(12.dp.toPx())
        if (colors.hasOutlines) {
            drawRoundRect(outline, start, mark, corner, Stroke(1.dp.toPx()))
        } else {
            val shades = (if (colors.isLight) listOf(0.24f, 0.10f) else listOf(0.50f, 0.20f)).map { accent.copy(alpha = it) }
            val fill = Brush.verticalGradient(shades, start.y, start.y + mark.height)
            drawRoundRect(fill, start, mark, corner)
        }
    }
}

@Composable
private fun Badge(count: Int, modifier: Modifier) {
    Text(
        text = if (count > 99) "99+" else count.toString(),
        modifier = modifier
            .padding(4.dp)
            .background(LaceTheme.colors["activityBarBadge.background"], CircleShape)
            .padding(horizontal = 4.dp),
        color = LaceTheme.colors["activityBarBadge.foreground"],
        fontSize = 9.sp,
        lineHeight = 14.sp,
        maxLines = 1,
    )
}

@Composable
internal fun ManageMenu(
    workbench: Workbench,
    isOpen: Boolean,
    offset: DpOffset = DpOffset.Zero,
    onClose: () -> Unit,
) {
    CommandMenu(
        workbench = workbench,
        isOpen = isOpen,
        onClose = onClose,
        groups = listOf(
            listOf("workbench.action.showCommands", "workbench.trust.manage"),
            listOf(
                "workbench.action.openSettings",
                "workbench.action.openGlobalKeybindings",
                "workbench.action.selectTheme",
                "workbench.action.selectIconTheme",
                "lace.keyRow",
            ),
            listOf("lace.chooseAgent", "lace.apiKeys", "lace.skills"),
            listOf("lace.showConnection", "lace.testEditor", "lace.about"),
        ),
        offset = offset,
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
    BackHandler(enabled = explorer.marked != null) { explorer.stopMarking() }

    val drag = remember(explorer, list) { TreeDrag(explorer, list) }
    val haptics = LocalHapticFeedback.current
    var menu by remember(project) { mutableStateOf<HostPath?>(null) }
    val onHold = { path: HostPath ->
        if (explorer.marked != null) {
            explorer.toggleMark(path)
        } else {
            explorer.selected = path
            menu = path
        }
    }
    DragEffects(drag, explorer, list)
    val dropTarget = drag.target

    Column(modifier.fillMaxHeight().background(LaceTheme.colors["sideBar.background"])) {
        Text(
            text = stringResource(R.string.explorer).uppercase(),
            modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp),
            color = LaceTheme.colors["sideBarTitle.foreground"],
            fontSize = 11.sp,
        )
        if (explorer.marked == null) ProjectRow(workbench, project) else SelectionRow(workbench, explorer)
        Box(Modifier.fillMaxWidth().weight(1f)) {
            LazyColumn(
                state = list,
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (dropTarget == explorer.root) {
                            Modifier.background(LaceTheme.colors["list.dropBackground"])
                        } else {
                            Modifier
                        },
                    )
                    .treeGestures(
                        drag = drag,
                        onLongPress = { haptics.performHapticFeedback(HapticFeedbackType.LongPress) },
                        onHold = onHold,
                    ),
                contentPadding = PaddingValues(bottom = 80.dp),
            ) {
                items(rows, key = { it.key }) { row ->
                    when (row) {
                        is TreeRow.Item -> ItemRow(
                            workbench = workbench,
                            row = row,
                            decoration = project.git.decorations[row.path],
                            isMarked = explorer.marked?.contains(row.path),
                            background = when {
                                dropTarget != null && row.path.isIn(dropTarget) -> "list.dropBackground"
                                explorer.marked?.contains(row.path) == true -> "list.activeSelectionBackground"
                                explorer.marked == null && row.path == selected -> "list.inactiveSelectionBackground"
                                else -> null
                            },
                            isMenuOpen = menu == row.path,
                            onCloseMenu = { menu = null },
                            onClick = {
                                if (explorer.marked != null) {
                                    explorer.toggleMark(row.path)
                                } else {
                                    explorer.selected = row.path
                                    if (row.isFolder) {
                                        explorer.toggle(row.path)
                                    } else {
                                        workbench.openFile(row.path, keep = doubleTap.tap(row.path))
                                    }
                                }
                            },
                            onToggle = { explorer.toggle(row.path) },
                            onHold = { onHold(row.path) },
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
            if (drag.isActive) DraggedItems(drag)
        }
    }
}

/** Follows the finger, a little above it so that it stays visible. */
@Composable
private fun DraggedItems(drag: TreeDrag) {
    val paths = drag.paths
    Text(
        text = if (paths.size == 1) {
            HostText.display(paths.first().name)
        } else {
            stringResource(R.string.selected_count, paths.size)
        },
        modifier = Modifier
            .offset {
                IntOffset(
                    drag.position.x.roundToInt() + 12.dp.roundToPx(),
                    drag.position.y.roundToInt() - 48.dp.roundToPx(),
                )
            }
            .background(LaceTheme.colors["list.activeSelectionBackground"], MaterialTheme.shapes.small)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        color = LaceTheme.colors["list.activeSelectionForeground"],
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun SelectionRow(workbench: Workbench, explorer: Explorer) {
    var isMenuOpen by remember { mutableStateOf(false) }
    val count = explorer.marked.orEmpty().size
    val description = stringResource(R.string.selected_count, count)
    Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
        IconAction(Codicon.Close, R.string.stop_selecting, width = 40.dp) { explorer.stopMarking() }
        Text(
            text = count.toString(),
            modifier = Modifier.weight(1f).semantics { contentDescription = description },
            color = LaceTheme.colors["foreground"],
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        IconAction(Codicon.Move, R.string.move_to, width = 40.dp) { workbench.moveTo(explorer.targets()) }
        IconAction(Codicon.Copy, R.string.copy, width = 40.dp) { explorer.copy(explorer.targets()) }
        IconAction(Codicon.Trash, R.string.delete, width = 40.dp) { explorer.delete(explorer.targets()) }
        Box {
            IconAction(Codicon.More, R.string.more, width = 40.dp) { isMenuOpen = true }
            CommandMenu(
                workbench = workbench,
                isOpen = isMenuOpen,
                onClose = { isMenuOpen = false },
                groups = listOf(listOf("lace.share", "explorer.download", "filesExplorer.cut")),
            )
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
                groups = listOf(
                    listOf("workbench.files.action.collapseExplorerFolders", "filesExplorer.paste"),
                    listOf("explorer.upload", "lace.importFolder", "lace.exportProject"),
                    listOf("workbench.action.files.openFolder", "workbench.action.closeFolder"),
                ),
            )
        }
    }
}

/**
 * [isMarked] is null unless several items are being selected. Then a tap marks the row, and only the arrow opens a
 * folder. Holding is handled by the list, [onHold] serves screen readers.
 */
@Composable
private fun ItemRow(
    workbench: Workbench,
    row: TreeRow.Item,
    decoration: Decoration?,
    isMarked: Boolean?,
    background: String?,
    isMenuOpen: Boolean,
    onCloseMenu: () -> Unit,
    onClick: () -> Unit,
    onToggle: () -> Unit,
    onHold: () -> Unit,
) {
    val colors = LaceTheme.colors
    val more = stringResource(R.string.more)
    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp)
                .clip(MaterialTheme.shapes.small)
                .heightIn(min = 40.dp)
                .then(if (background != null) Modifier.background(colors[background]) else Modifier)
                .clickable(onClick = onClick)
                .semantics {
                    if (isMarked != null) this.selected = isMarked
                    onLongClick(more) {
                        onHold()
                        true
                    }
                }
                .padding(start = indent(row.depth) - 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(width = 24.dp, height = 40.dp)
                    .then(
                        if (isMarked != null && row.isFolder) Modifier.clickable(onClick = onToggle) else Modifier,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    !row.isFolder -> Unit
                    row.isExpanded -> Glyph(Codicon.ChevronDown, stringResource(R.string.folder_expanded))
                    else -> Glyph(Codicon.ChevronRight, stringResource(R.string.folder_collapsed))
                }
            }
            FileIcon(row.name, row.path.parent?.name, row.isFolder, row.isExpanded)
            Text(
                text = HostText.display(row.name),
                modifier = Modifier.weight(1f).padding(start = 6.dp),
                color = colors[decoration?.color ?: "foreground"],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            decoration?.letter?.let {
                Text(it.toString(), Modifier.padding(start = 6.dp), colors[decoration.color], fontSize = 12.sp)
            }
            if (row.isLink) {
                Glyph(Codicon.Link, stringResource(R.string.link), size = 12.dp, colors["descriptionForeground"])
            }
            if (isMarked == true) Glyph(Codicon.Check, stringResource(R.string.marked))
        }
        CommandMenu(workbench, isMenuOpen, onClose = onCloseMenu, groups = ItemMenu)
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
