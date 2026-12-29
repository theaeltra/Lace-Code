package io.github.theaeltra.lacecode.workbench

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.ChangeKind
import io.github.theaeltra.lacecode.agent.ChangedFile
import io.github.theaeltra.lacecode.agent.Changes
import io.github.theaeltra.lacecode.agent.visible
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.theme.LaceTheme

private const val SHOWN_AT_FIRST = 50

/** The files that changed during a turn. */
@Composable
internal fun ChangesRow(agents: Agents, session: AgentSession, changes: Changes, onOpen: (ChangedFile) -> Unit) {
    var isOpen by rememberSaveable { mutableStateOf(true) }
    var showsAll by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(R.string.changed_during_turn, changes.count)
    val counts = counts(changes.files.sumOf { it.added ?: 0 }, changes.files.sumOf { it.removed ?: 0 })
    FoldRow(
        icon = Codicon.Files,
        status = null,
        title = buildAnnotatedString {
            withStyle(SpanStyle(fontWeight = FontWeight.Medium)) { append(title) }
            append("  ")
            append(counts)
        },
        isOpen = isOpen,
        onToggle = { isOpen = !isOpen },
    )
    if (!isOpen) return
    Column(Modifier.fillMaxWidth().padding(start = 16.dp)) {
        val shown = if (showsAll) changes.files else changes.files.take(SHOWN_AT_FIRST)
        for (file in shown) {
            FileRow(file, session.decisions[changes.turn to file.path], { onOpen(file) }) {
                agents.revert(session, changes.turn, listOf(file))
            }
        }
        Row {
            val open = changes.files.filter { it.canRevert && (changes.turn to it.path) !in session.decisions }
            if (changes.files.size > 1 && open.isNotEmpty()) {
                TextAction(R.string.revert_all) { agents.revert(session, changes.turn, open) }
            }
            if (shown.size < changes.files.size) TextAction(R.string.show_all_files) { showsAll = true }
        }
        val more = changes.count - changes.files.size
        if (more > 0) Remark(stringResource(R.string.changes_cut, more))
        if (changes.isIncomplete) Remark(stringResource(R.string.changes_incomplete))
        if (changes.isLate) Remark(stringResource(R.string.changes_late))
        Remark(stringResource(R.string.changes_by_anyone))
    }
}

@Composable
private fun FileRow(file: ChangedFile, decision: Decision?, onOpen: () -> Unit, onRevert: () -> Unit) {
    val colors = LaceTheme.colors
    val letter = when (file.kind) {
        ChangeKind.Created -> 'A'
        ChangeKind.Changed -> 'M'
        ChangeKind.Deleted -> 'D'
    }
    val path = remember(file.path) { visible(HostText.display(file.path)) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = stringResource(R.string.open_changes), role = Role.Button, onClick = onOpen)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(letter.toString(), color = colors[colorOf(letter)], fontSize = 12.sp, fontWeight = FontWeight.Medium)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(
                text = path.substringAfterLast('/'),
                color = colors["foreground"],
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val folder = path.substringBeforeLast('/', "")
            if (folder.isNotEmpty()) {
                Text(
                    text = folder,
                    color = colors["descriptionForeground"],
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.StartEllipsis,
                )
            }
        }
        when {
            decision == Decision.Reverted -> State(R.string.reverted)
            decision == Decision.Kept -> State(R.string.kept)
            !file.canRevert -> State(R.string.cannot_revert)
            file.added != null && file.removed != null -> Text(counts(file.added, file.removed), fontSize = 12.sp)
        }
        if (file.canRevert && decision != Decision.Reverted) {
            IconAction(Codicon.Discard, R.string.revert_file, onClick = onRevert)
        }
    }
}

@Composable
private fun State(label: Int) = Text(
    text = stringResource(label),
    modifier = Modifier.padding(end = 12.dp),
    color = LaceTheme.colors["descriptionForeground"],
    fontSize = 12.sp,
)

@Composable
private fun Remark(text: String) = Text(
    text = text,
    modifier = Modifier.padding(end = 16.dp, bottom = 4.dp),
    color = LaceTheme.colors["descriptionForeground"],
    fontSize = 12.sp,
)

@Composable
private fun counts(added: Int, removed: Int): AnnotatedString {
    val colors = LaceTheme.colors
    return buildAnnotatedString {
        withStyle(SpanStyle(color = colors["gitDecoration.addedResourceForeground"])) { append("+$added") }
        append(" ")
        withStyle(SpanStyle(color = colors["gitDecoration.deletedResourceForeground"])) { append("\u2212$removed") }
    }
}
