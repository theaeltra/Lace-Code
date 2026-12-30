package io.github.theaeltra.lacecode.workbench

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.theme.LaceTheme

@Composable
internal fun SearchPane(
    workbench: Workbench,
    project: Project,
    list: LazyListState,
    modifier: Modifier = Modifier,
) {
    val search = project.search
    val doubleTap = remember(project) { DoubleTap() }
    Column(modifier.fillMaxHeight().background(LaceTheme.colors["sideBar.background"])) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.search).uppercase(),
                modifier = Modifier.weight(1f).padding(start = 16.dp),
                color = LaceTheme.colors["sideBarTitle.foreground"],
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
            )
            IconAction(Codicon.Refresh, R.string.search_again, width = 40.dp) { search.refresh() }
        }
        SearchForm(search)
        Summary(search)
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            state = list,
            contentPadding = PaddingValues(bottom = 48.dp),
        ) {
            items(search.rows, key = { it.key }, contentType = { it is SearchRow.File }) { row ->
                when (row) {
                    is SearchRow.File -> FileRow(search, project, row)
                    is SearchRow.Match -> MatchRow(search, row) {
                        val match = row.match
                        workbench.openAt(row.file.path, match.line, match.column, keep = doubleTap.tap(row.key))
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchForm(search: ProjectSearch) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    TakeFocus(search.wantsFocus, focus) { search.wantsFocus = false }
    val onKey = { event: KeyEvent ->
        val query = toggled(search.query, event)
        if (query != null) search.change(query)
        query != null
    }
    // The results come while typing, so Enter only makes room for them.
    val onEnter: () -> Unit = { keyboard?.hide() }
    val field = Modifier.padding(start = 36.dp, end = 8.dp, top = 4.dp, bottom = 4.dp).fillMaxWidth()
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconAction(
            icon = if (search.isReplacing) Codicon.ChevronDown else Codicon.ChevronRight,
            label = if (search.isReplacing) R.string.hide_replace else R.string.show_replace,
            width = 36.dp,
        ) { search.showReplacement(!search.isReplacing) }
        QueryField(
            value = search.text,
            label = R.string.search,
            onValueChange = search::onTyped,
            onEnter = onEnter,
            onKey = onKey,
            modifier = Modifier.weight(1f).padding(end = 8.dp).focusRequester(focus),
            isWrong = search.problem != null,
        )
    }
    if (search.isReplacing) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            QueryField(
                value = search.replacement,
                label = R.string.replace_with,
                onValueChange = search::onReplacement,
                onEnter = onEnter,
                onKey = onKey,
                modifier = Modifier.weight(1f).padding(start = 36.dp),
            )
            IconAction(Codicon.ReplaceAll, R.string.replace_all, width = 40.dp, enabled = search.canReplace) {
                search.replaceAll()
            }
        }
    }
    Row(Modifier.padding(start = 36.dp), verticalAlignment = Alignment.CenterVertically) {
        QueryToggles(search.query) { search.change(it) }
        Toggle(Codicon.More, R.string.choose_files, search.showsFilters) { search.showsFilters = it }
    }
    if (search.showsFilters) {
        QueryField(search.include, R.string.files_to_include, search::onInclude, onEnter, onKey, field)
        QueryField(search.exclude, R.string.files_to_exclude, search::onExclude, onEnter, onKey, field)
    }
}

@Composable
private fun Summary(search: ProjectSearch) {
    val problem = search.problem
    val count = search.matchCount
    val files = search.results.size
    val text = when {
        search.query.text.isEmpty() -> null
        problem != null && !search.isRunning -> problem.text()
        search.isRunning && count == 0 -> stringResource(R.string.searching)
        count == 0 && search.done == null -> stringResource(R.string.no_matches)
        count == 0 -> null
        search.isTruncated -> stringResource(R.string.search_truncated, count, files)
        else -> stringResource(R.string.search_result, count, files)
    }
    if (text != null) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            color = LaceTheme.colors[if (problem != null) "errorForeground" else "descriptionForeground"],
            fontSize = 12.sp,
        )
    }
    val done = search.done ?: return
    Row(
        modifier = Modifier.fillMaxWidth().background(LaceTheme.colors["editorWidget.background"]).padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.replaced_in_files, done.matches, done.files),
            modifier = Modifier.weight(1f),
            color = LaceTheme.colors["foreground"],
        )
        TextAction(R.string.undo) { search.undo() }
    }
}

@Composable
private fun FileRow(search: ProjectSearch, project: Project, row: SearchRow.File) {
    val path = row.file.path
    val folder = path.parent?.takeIf { it != project.root }?.relativeTo(project.root)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp)
            .clip(MaterialTheme.shapes.small)
            .height(40.dp)
            .clickable { search.toggle(path) }
            .padding(start = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(if (row.isCollapsed) Codicon.ChevronRight else Codicon.ChevronDown)
        FileIcon(path.name, path.parent?.name)
        Text(
            text = buildAnnotatedString {
                append(HostText.display(path.name))
                if (folder != null) {
                    withStyle(SpanStyle(LaceTheme.colors["descriptionForeground"], fontSize = 12.sp)) {
                        append("  " + HostText.display(folder))
                    }
                }
            },
            modifier = Modifier.weight(1f).padding(start = 4.dp),
            color = LaceTheme.colors["foreground"],
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = row.file.matches.size.toString(),
            modifier = Modifier.padding(horizontal = 4.dp),
            color = LaceTheme.colors["descriptionForeground"],
            fontSize = 12.sp,
        )
        if (search.isReplacing) {
            IconAction(Codicon.ReplaceAll, R.string.replace_all_in_file, width = 40.dp, enabled = search.canReplace) {
                search.replace(row.file)
            }
        }
        IconAction(Codicon.Close, R.string.hide_result, width = 40.dp) { search.dismiss(row.file) }
    }
}

@Composable
private fun MatchRow(search: ProjectSearch, row: SearchRow.Match, onOpen: () -> Unit) {
    val colors = LaceTheme.colors
    val replacement = row.match.replacement.takeIf { search.isReplacing }
    val (text, range) = remember(row.match) { narrowed(row.match) }
    val found = SpanStyle(
        background = colors["editor.findMatchHighlightBackground"],
        textDecoration = if (replacement != null) TextDecoration.LineThrough else null,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp)
            .clip(MaterialTheme.shapes.small)
            .height(40.dp)
            .clickable(onClick = onOpen)
            .padding(start = 28.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = buildAnnotatedString {
                append(text.substring(0, range.first))
                withStyle(found) { append(text.substring(range.first, range.last + 1)) }
                if (replacement != null) {
                    withStyle(SpanStyle(colors["testing.iconPassed"])) { append(replacement.replace('\n', ' ')) }
                }
                append(text.substring(range.last + 1))
            },
            modifier = Modifier.weight(1f),
            color = colors["foreground"],
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (search.isReplacing) {
            IconAction(Codicon.Replace, R.string.replace_one, width = 40.dp, enabled = search.canReplace) {
                search.replace(row.file, row.match)
            }
        }
        IconAction(Codicon.Close, R.string.hide_result, width = 40.dp) { search.dismiss(row.file, row.match) }
    }
}
