package io.github.theaeltra.lacecode.workbench

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.editor.DiffKind
import io.github.theaeltra.lacecode.editor.DiffLine
import io.github.theaeltra.lacecode.editor.DiffRow
import io.github.theaeltra.lacecode.editor.NativeEditor
import io.github.theaeltra.lacecode.editor.TextDiff
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.theme.LaceTheme
import io.github.theaeltra.lacecode.theme.TokenStyle
import kotlinx.coroutines.launch

private val CodeFont = FontFamily(Font(R.font.jetbrains_mono))
private val CodeStyle = TextStyle(fontFamily = CodeFont, fontSize = 12.sp, lineHeight = 18.sp)

/** The version on disk and the open text in one list, in the place of the editor. */
@Composable
internal fun ReviewPane(workbench: Workbench, review: Review, modifier: Modifier = Modifier) {
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val rows = review.rows
    val diff = review.diff
    val stops = remember(rows) { rows.indices.filter { rows[it] is DiffRow.Change } }
    LaunchedEffect(diff != null) {
        stops.firstOrNull()?.let { list.scrollToItem(it) }
    }
    fun jump(row: Int?) {
        if (row != null) scope.launch { list.animateScrollToItem(row) }
    }

    Column(modifier.fillMaxWidth().background(LaceTheme.colors["editor.background"])) {
        Row(
            modifier = Modifier.fillMaxWidth().background(LaceTheme.colors["tab.activeBackground"]),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconAction(Codicon.Close, R.string.close) { workbench.closeReview() }
            Column(Modifier.weight(1f)) {
                Text(
                    text = HostText.display(review.file.path.name),
                    color = LaceTheme.colors["tab.activeForeground"],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (diff != null) {
                    Text(
                        text = stringResource(R.string.change_count, diff.changes.size),
                        color = LaceTheme.colors["descriptionForeground"],
                        fontSize = 12.sp,
                    )
                }
            }
            if (review.canUndo) IconAction(Codicon.Discard, R.string.undo) { review.undo() }
            IconAction(Codicon.ArrowUp, R.string.previous_change, enabled = stops.isNotEmpty()) {
                jump(stops.lastOrNull { it < list.firstVisibleItemIndex } ?: stops.firstOrNull())
            }
            IconAction(Codicon.ArrowDown, R.string.next_change, enabled = stops.isNotEmpty()) {
                jump(stops.firstOrNull { it > list.firstVisibleItemIndex })
            }
        }
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Side(R.string.side_disk, DiffKind.Removed)
            Side(R.string.side_mine, DiffKind.Added)
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            val problem = review.problem
            when {
                problem != null -> Note(problem.text()) { TextAction(R.string.try_again) { review.load() } }
                diff == null -> Box(Modifier.align(Alignment.Center)) { Loading() }
                diff.changes.isEmpty() -> Note(
                    stringResource(
                        if (review.hasHiddenDifference) R.string.only_endings_differ else R.string.no_differences,
                    ),
                )
                else -> {
                    val styles = tokenStyles()
                    val numberWidth = numberWidth(diff)
                    LazyColumn(state = list, modifier = Modifier.fillMaxWidth()) {
                        items(rows) { row ->
                            when (row) {
                                is DiffRow.Change -> ChangeRow(diff.changes[row.index].newStart + 1) {
                                    review.take(diff.changes[row.index])
                                }
                                is DiffRow.Gap -> GapRow(row.count) { review.open(row.start) }
                                is DiffRow.Line -> {
                                    val line = diff.lines[row.index]
                                    val target = if (line.newLine > 0) {
                                        line.newLine
                                    } else {
                                        diff.changes[line.change].newStart + 1
                                    }
                                    LineRow(line, styles, numberWidth) { workbench.goTo(target, 1) }
                                }
                            }
                        }
                    }
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().background(LaceTheme.colors["sideBar.background"]).padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            TextAction(R.string.use_disk, enabled = diff != null) {
                review.useDisk()
                workbench.closeReview()
            }
            val isConflict = review.file.conflict != null
            PanelButton(if (isConflict) R.string.keep_mine else R.string.save, enabled = diff != null) {
                review.keepMine()
                workbench.closeReview()
            }
        }
    }
}

@Composable
private fun BoxScope.Note(text: String, action: @Composable () -> Unit = {}) {
    Column(
        modifier = Modifier.align(Alignment.Center).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text, color = LaceTheme.colors["descriptionForeground"], textAlign = TextAlign.Center)
        action()
    }
}

@Composable
private fun Side(label: Int, kind: DiffKind) {
    Text(
        text = "${sign(kind)} ${stringResource(label)}",
        color = signColor(kind),
        fontSize = 12.sp,
    )
}

@Composable
private fun ChangeRow(line: Int, onTake: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(LaceTheme.colors["diffEditor.unchangedRegionBackground"])
            .padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.at_line, line),
            modifier = Modifier.weight(1f),
            color = LaceTheme.colors["descriptionForeground"],
            fontSize = 12.sp,
        )
        TextAction(R.string.take_from_disk, onClick = onTake)
    }
}

@Composable
private fun GapRow(count: Int, onOpen: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(LaceTheme.colors["diffEditor.unchangedRegionBackground"])
            .clickable(onClick = onOpen)
            .heightIn(min = 40.dp)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = stringResource(R.string.unchanged_lines, count),
            color = LaceTheme.colors["textLink.foreground"],
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun LineRow(line: DiffLine, styles: List<TokenStyle>, numberWidth: Dp, onOpen: () -> Unit) {
    val background = when (line.kind) {
        DiffKind.Same -> Color.Transparent
        DiffKind.Removed -> LaceTheme.colors["diffEditor.removedLineBackground"]
        DiffKind.Added -> LaceTheme.colors["diffEditor.insertedLineBackground"]
    }
    val mark = LaceTheme.colors[
        if (line.kind == DiffKind.Removed) "diffEditor.removedTextBackground" else "diffEditor.insertedTextBackground",
    ]
    val text = remember(line, styles) { styled(line, styles, mark) }
    val meaning = when (line.kind) {
        DiffKind.Same -> null
        DiffKind.Removed -> stringResource(R.string.side_disk)
        DiffKind.Added -> stringResource(R.string.side_mine)
    }
    Row(Modifier.fillMaxWidth().background(background).clickable(onClick = onOpen)) {
        Text(
            text = "${if (line.kind == DiffKind.Removed) line.oldLine else line.newLine}",
            modifier = Modifier.width(numberWidth),
            color = LaceTheme.colors["editorLineNumber.foreground"],
            textAlign = TextAlign.End,
            maxLines = 1,
            style = CodeStyle,
        )
        Text(
            text = sign(line.kind),
            modifier = Modifier
                .padding(horizontal = 6.dp)
                .semantics { if (meaning != null) contentDescription = meaning },
            color = signColor(line.kind),
            style = CodeStyle,
        )
        Text(
            text = text,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
            color = LaceTheme.colors["editor.foreground"],
            style = CodeStyle,
        )
    }
}

private fun sign(kind: DiffKind) = when (kind) {
    DiffKind.Same -> " "
    DiffKind.Removed -> "−"
    DiffKind.Added -> "+"
}

@Composable
private fun signColor(kind: DiffKind) = LaceTheme.colors[
    if (kind == DiffKind.Removed) {
        "gitDecoration.deletedResourceForeground"
    } else {
        "gitDecoration.addedResourceForeground"
    },
]

/** The styles by the numbers that Rust uses. */
@Composable
private fun tokenStyles(): List<TokenStyle> {
    val tokens = LaceTheme.tokens
    return remember(tokens) { NativeEditor.styles().split('\n').map { tokens[it] } }
}

@Composable
private fun numberWidth(diff: TextDiff): Dp {
    val digits = remember(diff) { diff.lines.maxOf { maxOf(it.oldLine, it.newLine) }.toString().length }
    return with(LocalDensity.current) { (digits * 7.4f).sp.toDp() } + 8.dp
}

private fun styled(line: DiffLine, styles: List<TokenStyle>, mark: Color): AnnotatedString = buildAnnotatedString {
    append(line.text)
    for (at in line.runs.indices step 3) {
        val style = styles.getOrNull(line.runs[at + 2]) ?: continue
        addStyle(
            SpanStyle(
                color = style.color,
                fontWeight = if (style.bold) FontWeight.Bold else null,
                fontStyle = if (style.italic) FontStyle.Italic else null,
                textDecoration = if (style.underline) TextDecoration.Underline else null,
            ),
            line.runs[at],
            line.runs[at] + line.runs[at + 1],
        )
    }
    for (at in line.marks.indices step 2) {
        addStyle(SpanStyle(background = mark), line.marks[at], line.marks[at] + line.marks[at + 1])
    }
}
