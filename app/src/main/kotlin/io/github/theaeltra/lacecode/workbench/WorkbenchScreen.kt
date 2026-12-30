package io.github.theaeltra.lacecode.workbench

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.visibleProse
import io.github.theaeltra.lacecode.editor.EditorDocument
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.language.Severity
import io.github.theaeltra.lacecode.settings.Settings
import io.github.theaeltra.lacecode.theme.LaceTheme

private const val SLIDE_MS = 200

@Composable
internal fun WorkbenchScreen(workbench: Workbench) {
    val kind = workbench.themes.current.kind
    val icons = remember(workbench, kind) { FileIcons(workbench.iconThemes, workbench.languages, kind) }
    CompositionLocalProvider(LocalFileIcons provides icons) { Screen(workbench) }
}

@Composable
private fun Screen(workbench: Workbench) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(LaceTheme.colors["titleBar.activeBackground"])
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        val isWide = maxWidth >= 600.dp
        val drawerWidth = min(maxWidth - 56.dp, 400.dp)
        val hasRoom = maxWidth >= 840.dp
        SideEffect {
            workbench.isWide = isWide
            workbench.hasRoom = hasRoom
        }

        val browser = workbench.browser
        val project = workbench.project
        when {
            browser != null -> FolderBrowserScreen(workbench, browser)
            project == null -> StartScreen(workbench)
            else -> Shell(workbench, project, isWide, hasRoom, drawerWidth)
        }
        workbench.quick?.let { if (browser == null) QuickOpen(workbench, it) }
        Column(Modifier.align(Alignment.BottomCenter)) {
            workbench.project?.extensionHost?.let { ExtensionBars(it) }
            TransferBar(workbench.transfers)
            NoticeBar(workbench.notices)
        }
        Dialogs(workbench)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Shell(
    workbench: Workbench,
    project: Project,
    isWide: Boolean,
    hasRoom: Boolean,
    drawerWidth: Dp,
) {
    val lists = remember(project) { SideLists() }
    val active = project.editors.active
    LaunchedEffect(project, active?.path) {
        active?.let { project.explorer.reveal(it.path) }
    }

    val terminals = project.terminals
    val isPanelOpen = terminals.height != PanelHeight.Closed
    // With the keyboard open, half of what is left would be too small on a phone.
    val isPanelFull = terminals.height == PanelHeight.Full ||
        isPanelOpen && !isWide && workbench.isTerminalFocused && WindowInsets.isImeVisible
    val review = workbench.review?.takeIf { workbench.reviewedFrom === active }
    LaunchedEffect(active) {
        if (workbench.reviewedFrom !== active) workbench.closeReview()
    }
    BackHandler(enabled = review != null) { workbench.leaveReview() }
    BackHandler(enabled = isPanelOpen) { workbench.closePanel() }

    Column(Modifier.fillMaxSize()) {
        TitleBar(workbench, project)
        ConnectionBanner(workbench)
        OldHostBanner(workbench)
        SharedStorageBanner(workbench, project.root)
        TrustBanner(workbench, project.root)
        Row(Modifier.fillMaxWidth().weight(1f)) {
            if (isWide) {
                ActivityBar(workbench)
                if (workbench.isSideBarVisible) {
                    SideBar(workbench, project, lists, Modifier.width(280.dp))
                }
            }
            Column(Modifier.weight(1f).fillMaxHeight()) {
                if (!isPanelFull && review != null) {
                    ReviewPane(workbench, review, Modifier.weight(1f))
                } else if (!isPanelFull) {
                    if (project.editors.open.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(40.dp)
                                .background(LaceTheme.colors["tab.inactiveBackground"]),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.weight(1f)) { Tabs(workbench, project) }
                            PreviewButton(workbench)
                        }
                        if (!WindowInsets.isImeVisible) Breadcrumbs(workbench, project)
                    }
                    EditorPane(workbench, project, Modifier.weight(1f))
                }
                if (isPanelOpen) TerminalPanel(workbench, terminals, Modifier.weight(1f))
            }
            if (project.agents.isOpen && hasRoom) AgentPane(workbench, project, Modifier.width(360.dp))
        }
        if (!WindowInsets.isImeVisible) {
            StatusBar(workbench, project)
        } else if ((workbench.isEditorFocused || workbench.isTerminalFocused) && workbench.settings.values[Settings.ShowsKeyRow]) {
            KeyRow(workbench.keys, workbench.rowKeys)
        }
    }

    if (!isWide) Drawer(workbench, project, lists, drawerWidth)
    if (project.agents.isOpen && !hasRoom) {
        BackHandler {
            if (project.agents.isListed) project.agents.closeList() else project.agents.isOpen = false
        }
        AgentPane(workbench, project, Modifier.fillMaxSize().pointerInput(Unit) {})
    }
}

@Composable
private fun Drawer(workbench: Workbench, project: Project, lists: SideLists, width: Dp) {
    BackHandler(enabled = workbench.isDrawerOpen) { workbench.closeDrawer() }
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = workbench.isDrawerOpen,
            enter = fadeIn(tween(SLIDE_MS)),
            exit = fadeOut(tween(SLIDE_MS)),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.5f))
                    .pointerInput(workbench) { detectTapGestures { workbench.closeDrawer() } },
            )
        }
        AnimatedVisibility(
            visible = workbench.isDrawerOpen,
            enter = slideInHorizontally(tween(SLIDE_MS)) { -it },
            exit = slideOutHorizontally(tween(SLIDE_MS)) { -it },
        ) {
            // Touches between the controls must not reach what is below.
            Row(Modifier.width(width).fillMaxHeight().pointerInput(Unit) {}) {
                ActivityBar(workbench)
                SideBar(workbench, project, lists, Modifier.weight(1f))
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TitleBar(workbench: Workbench, project: Project) {
    val file = project.editors.active
    var isMenuOpen by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .background(LaceTheme.colors["titleBar.activeBackground"]),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconAction(Codicon.Menu, R.string.toggle_side_bar) { workbench.toggleSideBar() }
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .combinedClickable(
                    onLongClickLabel = stringResource(R.string.copy_path),
                    onLongClick = { workbench.copyPath(file?.path ?: project.root) },
                    onClickLabel = stringResource(R.string.go_to_file),
                    onClick = { workbench.openQuick("") },
                )
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = HostText.display(file?.path?.name ?: project.name),
                modifier = Modifier.weight(1f, fill = false),
                color = LaceTheme.colors["titleBar.activeForeground"],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Glyph(Codicon.ChevronDown, size = 12.dp)
        }
        IconAction(
            icon = Codicon.Run,
            label = R.string.run_last_task,
            holdLabel = R.string.choose_task,
            onHold = { project.tasks.open() },
        ) { project.tasks.runLast() }
        IconAction(Codicon.Terminal, R.string.toggle_panel) { workbench.togglePanel() }
        Box {
            val needsAnswer = project.agents.needsAnswer
            IconAction(
                icon = Codicon.Sparkle,
                label = if (needsAnswer) R.string.agent_waits else R.string.agent,
            ) { workbench.toggleAgents() }
            if (needsAnswer) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                        .size(8.dp)
                        .background(LaceTheme.colors["activityBarBadge.background"], CircleShape),
                )
            }
        }
        Box {
            IconAction(Codicon.More, R.string.more) { isMenuOpen = true }
            CommandMenu(
                workbench = workbench,
                isOpen = isMenuOpen,
                onClose = { isMenuOpen = false },
                ids = listOf(
                    "workbench.action.files.save",
                    "workbench.action.files.saveAll",
                    "workbench.files.action.compareWithSaved",
                    "undo",
                    "redo",
                    "actions.find",
                    "editor.action.startFindReplaceAction",
                    "editor.action.toggleWordWrap",
                    "markdown.showPreview",
                    "git.openChange",
                    "lace.extensionActions",
                    "copyFilePath",
                    "lace.shareFile",
                    "workbench.action.closeActiveEditor",
                    "workbench.action.closeFolder",
                    "workbench.action.showCommands",
                ),
            )
        }
    }
}

@Composable
private fun Tabs(workbench: Workbench, project: Project) {
    val editors = project.editors
    val open = editors.open
    val list = rememberLazyListState()
    val doubleTap = remember { DoubleTap() }
    val activeIndex = open.indexOf(editors.active)
    LaunchedEffect(activeIndex, open.size) {
        val isVisible = list.layoutInfo.visibleItemsInfo.any {
            it.index == activeIndex && it.offset >= 0 &&
                it.offset + it.size <= list.layoutInfo.viewportEndOffset
        }
        if (activeIndex >= 0 && !isVisible) list.animateScrollToItem(activeIndex)
    }
    LazyRow(
        state = list,
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
            .background(LaceTheme.colors["tab.inactiveBackground"]),
    ) {
        items(open, key = { it.id }) { file ->
            val isShared = open.any { it !== file && it.path.name == file.path.name }
            Tab(
                workbench = workbench,
                file = file,
                folder = if (isShared) file.path.parent?.name else null,
                isActive = file === editors.active,
                onClick = {
                    if (doubleTap.tap(file.id)) editors.open(file.path, keep = true) else editors.activate(file)
                },
                onHold = { editors.activate(file) },
                onClose = { editors.close(file) },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Tab(
    workbench: Workbench,
    file: OpenFile,
    folder: String?,
    isActive: Boolean,
    onClick: () -> Unit,
    onHold: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = LaceTheme.colors
    var isMenuOpen by remember { mutableStateOf(false) }
    val name = HostText.display(file.path.name)
    val line = colors[if (isActive) "tab.activeBorderTop" else "tab.border"]
    Box {
        Row(
            modifier = Modifier
                .fillMaxHeight()
                .background(colors[if (isActive) "tab.activeBackground" else "tab.inactiveBackground"])
                .drawBehind {
                    val thin = 1.dp.toPx()
                    if (isActive) drawRect(line, size = Size(size.width, 2 * thin))
                    else drawRect(line, Offset(size.width - thin, 0f), Size(thin, size.height))
                }
                .combinedClickable(
                    role = Role.Tab,
                    onLongClick = {
                        onHold()
                        isMenuOpen = true
                    },
                    onClick = onClick,
                )
                .semantics { selected = isActive }
                .padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FileIcon(file.path.name, file.path.parent?.name)
            Text(
                text = name,
                modifier = Modifier.widthIn(max = 180.dp),
                color = colors[if (isActive) "tab.activeForeground" else "tab.inactiveForeground"],
                fontStyle = if (file.isPreview) FontStyle.Italic else FontStyle.Normal,
                textDecoration = if (file.conflict == Conflict.Deleted) TextDecoration.LineThrough else null,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (folder != null) {
                Text(
                    text = HostText.display(folder),
                    modifier = Modifier.widthIn(max = 100.dp),
                    color = colors["descriptionForeground"],
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clickable(role = Role.Button, onClick = onClose),
                contentAlignment = Alignment.Center,
            ) {
                Glyph(
                    icon = if (file.isDirty) Codicon.Unsaved else Codicon.Close,
                    description = stringResource(
                        if (file.isDirty) R.string.close_unsaved_file else R.string.close_file,
                        name,
                    ),
                )
            }
        }
        CommandMenu(
            workbench = workbench,
            isOpen = isMenuOpen,
            onClose = { isMenuOpen = false },
            ids = listOf(
                "workbench.action.closeActiveEditor",
                "workbench.action.closeUnmodifiedEditors",
                "copyFilePath",
                "copyRelativeFilePath",
            ),
        )
    }
}

@Composable
private fun StatusBar(workbench: Workbench, project: Project) {
    val file = project.editors.active
    val branch = project.git.repository?.let { it.branch ?: it.commit?.take(7) }
    if (file == null && branch == null && workbench.server == null) return
    val color = LaceTheme.colors["statusBar.foreground"]
    val border = LaceTheme.colors["statusBar.border"]
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(28.dp)
            .background(LaceTheme.colors["statusBar.background"])
            .drawBehind { drawRect(border, size = Size(size.width, 1.dp.toPx())) }
            .clickable(role = Role.Button) {
                if (file != null) workbench.isStatusOpen = true else workbench.showSideBar(SideView.SourceControl)
            }
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        workbench.server?.let { server ->
            Row(
                modifier = Modifier
                    .fillMaxHeight()
                    .clickable(role = Role.Button) { workbench.isServersOpen = true },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Glyph(Codicon.Remote, stringResource(R.string.connect_to_server), size = 12.dp, color = color)
                Text(
                    text = visibleProse(server),
                    modifier = Modifier.widthIn(max = 120.dp),
                    color = color,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (branch != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Glyph(Codicon.SourceControl, stringResource(R.string.branch), size = 12.dp, color = color)
                Text(
                    text = branch,
                    modifier = Modifier.widthIn(max = 160.dp),
                    color = color,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (file == null) return@Row
        val problem = workbench.tools.problem
        if (problem != null) {
            SeverityGlyph(problem.severity)
        } else {
            val errors = project.servers.errors
            val warnings = project.servers.warnings
            if (errors > 0) ProblemCount(Severity.Error, errors, color)
            if (warnings > 0) ProblemCount(Severity.Warning, warnings, color)
        }
        Text(
            text = problem?.let { visibleProse(it.message.lineSequence().first()) }
                ?: workbench.caret.place?.let { stringResource(R.string.line_and_column, it.line, it.column) }
                ?: HostText.display(file.path.relativeTo(project.root)),
            modifier = Modifier.weight(1f),
            color = color,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = if (problem == null) TextOverflow.StartEllipsis else TextOverflow.Ellipsis,
        )
        project.extensionHost?.let { StatusItems(it, color) }
        if (file.isSaving) Text(stringResource(R.string.saving), color = color, fontSize = 12.sp, maxLines = 1)
        Text(languageOf(file), color = color, fontSize = 12.sp, maxLines = 1)
    }
}

@Composable
private fun ProblemCount(severity: Severity, count: Int, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        SeverityGlyph(severity)
        Text(count.toString(), color = color, fontSize = 12.sp)
    }
}

@Composable
internal fun languageOf(file: OpenFile): String {
    val name = file.path.name
    return remember(name) { EditorDocument.languageName(name) } ?: stringResource(R.string.plain_text)
}

/** The scroll positions stay when the drawer closes. */
private class SideLists {
    val explorer = LazyListState()
    val search = LazyListState()
    val sourceControl = LazyListState()
    val extensions = LazyListState()
    val panels = LazyListState()
}

@Composable
private fun SideBar(workbench: Workbench, project: Project, lists: SideLists, modifier: Modifier) {
    when (workbench.sideView) {
        SideView.Explorer -> ExplorerPane(workbench, project, lists.explorer, modifier)
        SideView.Search -> SearchPane(workbench, project, lists.search, modifier)
        SideView.SourceControl -> SourceControlPane(workbench, project, lists.sourceControl, modifier)
        SideView.Extensions -> ExtensionsPane(workbench, lists.extensions, modifier)
        SideView.Panels -> ExtensionViewsPane(project.extensionHost, lists.panels, modifier)
    }
}
