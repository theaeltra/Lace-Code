package io.github.theaeltra.lacecode.workbench

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.GitOperation
import io.github.theaeltra.lacecode.host.GitState
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.theme.LaceTheme

private sealed interface ChangeRow {
    val key: String

    class Group(val group: ChangeGroup, val changes: List<Change>) : ChangeRow {
        override val key get() = group.name
    }

    class File(val change: Change) : ChangeRow {
        override val key get() = "${change.group.name}/${change.path.text}"
    }
}

@Composable
internal fun SourceControlPane(
    workbench: Workbench,
    project: Project,
    list: LazyListState,
    modifier: Modifier = Modifier,
) {
    val git = project.git
    val isTrusted = workbench.state.trusts(project.root)
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(git, isTrusted, owner) {
        if (isTrusted) owner.repeatOnLifecycle(Lifecycle.State.STARTED) { git.watch() }
    }
    Column(modifier.fillMaxHeight().background(LaceTheme.colors["sideBar.background"])) {
        Header(workbench, git, isTrusted)
        val repository = git.repository
        val problem = git.problem
        when {
            !isTrusted -> Empty(stringResource(R.string.git_is_off)) {
                PanelButton(R.string.trust_folder) { workbench.trust(project.root) }
            }
            problem != null && repository == null -> Empty(problem.text()) {
                TextAction(R.string.try_again) { git.refresh() }
            }
            !git.isKnown -> Unit
            repository == null -> {
                Activity(git)
                Failure(git)
                Empty(stringResource(R.string.no_repository)) {
                    PanelButton(R.string.initialize_repository, enabled = git.busy == null) { git.initialize() }
                }
            }
            else -> Repository(workbench, project, repository, list, Modifier.weight(1f))
        }
    }
    if (git.isPickingBranch) BranchPicker(git)
}

@Composable
private fun Header(workbench: Workbench, git: SourceControl, isTrusted: Boolean) {
    var isMenuOpen by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = stringResource(R.string.source_control).uppercase(),
            modifier = Modifier.weight(1f).padding(start = 16.dp),
            color = LaceTheme.colors["sideBarTitle.foreground"],
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
        )
        IconAction(Codicon.Refresh, R.string.git_refresh, width = 40.dp, enabled = isTrusted) { git.refresh() }
        Box {
            IconAction(Codicon.More, R.string.more, width = 40.dp) { isMenuOpen = true }
            CommandMenu(
                workbench = workbench,
                isOpen = isMenuOpen,
                onClose = { isMenuOpen = false },
                ids = listOf(
                    "git.pull",
                    "git.push",
                    "git.fetch",
                    "git.checkout",
                    "git.commitAmend",
                    "git.stageAll",
                    "git.unstageAll",
                    "workbench.trust.manage",
                ),
            )
        }
    }
}

@Composable
private fun Empty(text: String, action: @Composable () -> Unit) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(text, Modifier.padding(bottom = 8.dp), color = LaceTheme.colors["foreground"])
        action()
    }
}

@Composable
private fun Repository(
    workbench: Workbench,
    project: Project,
    repository: GitState,
    list: LazyListState,
    modifier: Modifier,
) {
    val git = project.git
    val doubleTap = remember(project) { DoubleTap() }
    val rows = remember(git.changes) {
        ChangeGroup.entries.flatMap { group ->
            val changes = git.changes.filter { it.group == group }
            if (changes.isEmpty()) {
                emptyList()
            } else {
                listOf(ChangeRow.Group(group, changes)) + changes.map { ChangeRow.File(it) }
            }
        }
    }
    Column(modifier) {
        BranchRow(git, repository)
        repository.operation?.let { OperationRow(git, it) }
        CommitForm(git)
        Activity(git)
        Failure(git)
        git.problem?.let {
            Text(it.text(), Modifier.padding(horizontal = 16.dp), color = LaceTheme.colors["errorForeground"])
        }
        if (rows.isEmpty()) {
            Text(
                text = stringResource(R.string.no_changes),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                color = LaceTheme.colors["descriptionForeground"],
            )
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            state = list,
            contentPadding = PaddingValues(bottom = 48.dp),
        ) {
            items(rows, key = { it.key }, contentType = { it is ChangeRow.Group }) { row ->
                when (row) {
                    is ChangeRow.Group -> GroupRow(git, row)
                    is ChangeRow.File -> FileRow(git, repository, row.change) {
                        val change = row.change
                        if (doubleTap.tap(row.key) && change.letter != 'D' && !change.isSubmodule) {
                            workbench.openFile(change.path, keep = true)
                        } else {
                            workbench.review(change)
                        }
                    }
                }
            }
            if (repository.isTruncated) {
                item {
                    Text(
                        text = stringResource(R.string.too_many_changes),
                        modifier = Modifier.padding(16.dp),
                        color = LaceTheme.colors["descriptionForeground"],
                    )
                }
            }
        }
    }
}

@Composable
private fun BranchRow(git: SourceControl, repository: GitState) {
    val name = repository.branch ?: repository.commit?.take(SHORT_ID) ?: stringResource(R.string.no_branch)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(
            modifier = Modifier
                .weight(1f)
                .height(48.dp)
                .clickable(onClickLabel = stringResource(R.string.switch_branch)) { git.pickBranch() }
                .padding(start = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Glyph(Codicon.SourceControl)
            Text(
                text = name,
                modifier = Modifier.weight(1f, fill = false).padding(horizontal = 6.dp),
                color = LaceTheme.colors["foreground"],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Glyph(Codicon.ChevronDown)
        }
        val isIdle = git.busy == null
        when {
            repository.branch == null || repository.commit == null -> Unit
            repository.upstream == null ->
                TextAction(R.string.publish_branch, enabled = isIdle) { git.sync() }
            else -> {
                val counts = stringResource(R.string.ahead_behind, repository.behind, repository.ahead)
                if (repository.ahead + repository.behind > 0) {
                    Text(
                        text = "${repository.behind}↓ ${repository.ahead}↑",
                        modifier = Modifier.semantics { contentDescription = counts },
                        color = LaceTheme.colors["descriptionForeground"],
                        fontSize = 12.sp,
                    )
                }
                TextAction(R.string.sync, enabled = isIdle) { git.sync() }
            }
        }
    }
}

@Composable
private fun OperationRow(git: SourceControl, operation: GitOperation) {
    var isAsking by remember(operation) { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxWidth()
            .background(LaceTheme.colors["inputValidation.warningBackground"])
            .padding(start = 16.dp, top = 8.dp),
    ) {
        val text = when (operation) {
            GitOperation.Merge -> R.string.merge_running
            GitOperation.Rebase -> R.string.rebase_running
            GitOperation.CherryPick -> R.string.cherry_pick_running
            GitOperation.Revert -> R.string.revert_running
        }
        Text(stringResource(text), Modifier.padding(end = 16.dp), color = LaceTheme.colors["foreground"])
        Row(Modifier.align(Alignment.End)) {
            val isIdle = git.busy == null
            TextAction(R.string.abort, enabled = isIdle) { isAsking = true }
            if (operation != GitOperation.Merge) {
                val isResolved = git.changes.none { it.group == ChangeGroup.Merge }
                TextAction(R.string.continue_operation, enabled = isIdle && isResolved) { git.proceed() }
            }
        }
    }
    if (isAsking) {
        AlertDialog(
            onDismissRequest = { isAsking = false },
            title = { Text(stringResource(R.string.abort_question)) },
            text = { Text(stringResource(R.string.abort_explained)) },
            confirmButton = {
                TextAction(R.string.abort) {
                    isAsking = false
                    git.abort()
                }
            },
            dismissButton = { TextAction(R.string.cancel) { isAsking = false } },
        )
    }
}

@Composable
private fun CommitForm(git: SourceControl) {
    val colors = LaceTheme.colors
    val label = stringResource(R.string.commit_message)
    Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        BasicTextField(
            value = git.message,
            onValueChange = { git.message = it },
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, colors["input.border"], MaterialTheme.shapes.small)
                .background(colors["input.background"], MaterialTheme.shapes.small)
                .padding(8.dp)
                .onPreviewKeyEvent {
                    val isCommit = it.isCtrlPressed && (it.key == Key.Enter || it.key == Key.NumPadEnter)
                    if (isCommit && it.type == KeyEventType.KeyDown && git.canCommit) git.commit()
                    isCommit
                }
                .semantics { contentDescription = label },
            textStyle = TextStyle(color = colors["input.foreground"], fontSize = 14.sp),
            cursorBrush = SolidColor(colors["editorCursor.foreground"]),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            maxLines = 6,
            decorationBox = { field ->
                Box {
                    if (git.message.text.isEmpty()) Text(label, color = colors["descriptionForeground"], maxLines = 1)
                    field()
                }
            },
        )
        PanelButton(
            label = if (git.hasStaged || git.changes.isEmpty()) R.string.commit else R.string.commit_all,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            enabled = git.canCommit,
        ) { git.commit() }
    }
}

@Composable
private fun Activity(git: SourceControl) {
    val busy = git.busy ?: return
    Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = git.progress?.takeIf { it.isNotBlank() } ?: stringResource(busy),
            modifier = Modifier.weight(1f),
            color = LaceTheme.colors["descriptionForeground"],
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        TextAction(R.string.cancel) { git.cancel() }
    }
}

@Composable
private fun Failure(git: SourceControl) {
    val failure = git.failure ?: return
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .background(LaceTheme.colors["inputValidation.errorBackground"], MaterialTheme.shapes.small)
            .padding(start = 8.dp),
    ) {
        Column(Modifier.weight(1f).padding(top = 8.dp)) {
            Text(
                text = failure.message.text(),
                modifier = Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState()),
                color = LaceTheme.colors["foreground"],
            )
            when (val offer = failure.offer) {
                null -> Unit
                GitOffer.Merge -> TextAction(R.string.merge) { git.accept(offer) }
                is GitOffer.Terminal -> TextAction(R.string.run_in_terminal) { git.accept(offer) }
            }
        }
        IconAction(Codicon.Close, R.string.close, width = 40.dp) { git.failure = null }
    }
}

@Composable
private fun GroupRow(git: SourceControl, row: ChangeRow.Group) {
    Row(
        modifier = Modifier.fillMaxWidth().height(40.dp).padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "${stringResource(row.group.title)}  ${row.changes.size}",
            modifier = Modifier.weight(1f),
            color = LaceTheme.colors["foreground"],
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val isIdle = git.busy == null
        when (row.group) {
            ChangeGroup.Merge -> Unit
            ChangeGroup.Staged ->
                IconAction(Codicon.Remove, R.string.unstage_all, width = 40.dp, enabled = isIdle) {
                    git.unstage(row.changes)
                }
            ChangeGroup.Changes -> {
                IconAction(Codicon.Discard, R.string.discard_all, width = 40.dp, enabled = isIdle) {
                    git.discard(row.changes)
                }
                IconAction(Codicon.Add, R.string.stage_all, width = 40.dp, enabled = isIdle) { git.stage(row.changes) }
            }
        }
    }
}

@Composable
private fun FileRow(git: SourceControl, repository: GitState, change: Change, onOpen: () -> Unit) {
    val colors = LaceTheme.colors
    val folder = change.path.parent?.relativeTo(repository.root)?.takeIf { it.isNotEmpty() }
    val color = colors[colorOf(change.letter)]
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp)
            .clip(MaterialTheme.shapes.small)
            .height(40.dp)
            .clickable(onClick = onOpen)
            .padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FileIcon(change.path.name, change.path.parent?.name)
        Text(
            text = buildAnnotatedString {
                val isGone = change.letter == 'D'
                withStyle(SpanStyle(textDecoration = if (isGone) TextDecoration.LineThrough else null)) {
                    append(HostText.display(change.path.name))
                }
                if (folder != null) {
                    withStyle(SpanStyle(colors["descriptionForeground"], fontSize = 12.sp)) {
                        append("  " + HostText.display(folder))
                    }
                }
            },
            modifier = Modifier.weight(1f).padding(start = 4.dp),
            color = colors["foreground"],
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(change.letter.toString(), Modifier.padding(horizontal = 4.dp), color = color, fontSize = 12.sp)
        val isIdle = git.busy == null
        when (change.group) {
            ChangeGroup.Merge ->
                IconAction(Codicon.Add, R.string.mark_resolved, width = 40.dp, enabled = isIdle) {
                    git.stage(listOf(change))
                }
            ChangeGroup.Staged ->
                IconAction(Codicon.Remove, R.string.unstage, width = 40.dp, enabled = isIdle) {
                    git.unstage(listOf(change))
                }
            ChangeGroup.Changes -> {
                if (!change.isSubmodule) {
                    IconAction(Codicon.Discard, R.string.discard, width = 40.dp, enabled = isIdle) {
                        git.discard(listOf(change))
                    }
                }
                IconAction(Codicon.Add, R.string.stage, width = 40.dp, enabled = isIdle) { git.stage(listOf(change)) }
            }
        }
    }
}

@Composable
private fun BranchPicker(git: SourceControl) {
    var filter by remember { mutableStateOf(TextFieldValue()) }
    val name = filter.text.trim()
    val branches = git.branches
    val found = branches.orEmpty().filter { name.isEmpty() || it.name.contains(name, ignoreCase = true) }
    AlertDialog(
        onDismissRequest = { git.isPickingBranch = false },
        title = { Text(stringResource(R.string.switch_branch)) },
        text = {
            Column {
                QueryField(
                    value = filter,
                    label = R.string.find_or_name_branch,
                    onValueChange = { filter = it },
                    onEnter = { found.singleOrNull()?.let { git.switchTo(it) } },
                    onKey = { false },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (branches == null) Loading()
                LazyColumn(Modifier.heightIn(max = 320.dp).padding(top = 8.dp)) {
                    if (branches != null && name.isNotEmpty() && branches.none { !it.isRemote && it.name == name }) {
                        item(key = "create") {
                            PickerRow(Codicon.Add, stringResource(R.string.create_branch, name), null) {
                                git.createBranch(name)
                            }
                        }
                    }
                    items(found, key = { "${it.isRemote}/${it.name}" }) { branch ->
                        val icon = when {
                            branch.isCurrent -> Codicon.Check
                            branch.isRemote -> Codicon.Sync
                            else -> Codicon.SourceControl
                        }
                        PickerRow(icon, branch.name, branch.subject) { git.switchTo(branch) }
                    }
                }
            }
        },
        confirmButton = { TextAction(R.string.cancel) { git.isPickingBranch = false } },
    )
}

@Composable
private fun PickerRow(icon: Codicon, title: String, detail: String?, onPick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClick = onPick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(icon)
        Column(Modifier.padding(start = 8.dp)) {
            Text(title, color = LaceTheme.colors["foreground"], maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!detail.isNullOrEmpty()) {
                Text(
                    text = detail,
                    color = LaceTheme.colors["descriptionForeground"],
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private const val SHORT_ID = 7
