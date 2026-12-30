package io.github.theaeltra.lacecode.workbench

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.AgentItem
import io.github.theaeltra.lacecode.agent.AgentText
import io.github.theaeltra.lacecode.agent.Block
import io.github.theaeltra.lacecode.agent.MarkKind
import io.github.theaeltra.lacecode.agent.Note
import io.github.theaeltra.lacecode.agent.NoteLevel
import io.github.theaeltra.lacecode.agent.Plan
import io.github.theaeltra.lacecode.agent.PlanStatus
import io.github.theaeltra.lacecode.agent.RichText
import io.github.theaeltra.lacecode.agent.ToolCall
import io.github.theaeltra.lacecode.agent.ToolContent
import io.github.theaeltra.lacecode.agent.ToolKind
import io.github.theaeltra.lacecode.agent.ToolStatus
import io.github.theaeltra.lacecode.agent.TurnEnd
import io.github.theaeltra.lacecode.agent.Unrecorded
import io.github.theaeltra.lacecode.agent.UserMessage
import io.github.theaeltra.lacecode.agent.absolute
import io.github.theaeltra.lacecode.agent.linkTarget
import io.github.theaeltra.lacecode.agent.readMarkdown
import io.github.theaeltra.lacecode.agent.text
import io.github.theaeltra.lacecode.agent.visible
import io.github.theaeltra.lacecode.agent.visibleProse
import io.github.theaeltra.lacecode.editor.DiffRow
import io.github.theaeltra.lacecode.editor.TextDiff
import io.github.theaeltra.lacecode.editor.compareTexts
import io.github.theaeltra.lacecode.editor.diffRows
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.terminal.TerminalLink
import io.github.theaeltra.lacecode.theme.LaceTheme

/** What an entry needs to show paths and to follow links. */
internal class AgentPlace(
    val root: HostPath,
    val home: HostPath?,
    private val open: (TerminalLink) -> Unit,
    private val refuse: (String) -> Unit,
    /** Goes to a heading of the same text. */
    private val goToHeading: ((String) -> Unit)? = null,
) {
    /** The path as the user knows it: relative inside the project, with `~` inside Termux home. */
    fun shown(path: String): String {
        val full = HostPath(absolute(path, root, home))
        val text = if (full != root && full.isIn(root)) full.relativeTo(root) else full.display(home)
        return visible(text)
    }

    fun follow(address: String) {
        if (goToHeading != null && address.startsWith("#")) return goToHeading.invoke(address.drop(1))
        val target = linkTarget(address)
        if (target == null) refuse(visible(address)) else open(target)
    }

    fun openFile(path: String, line: Int = 0) = open(TerminalLink.File(absolute(path, root, home), line, 0))
}

/** One row of a conversation. Long answers are split into their blocks, so that only the last one changes. */
internal sealed interface AgentRow {
    val key: String

    data class Entry(val item: AgentItem) : AgentRow {
        override val key = item.key.toString()
    }

    data class Part(val item: Long, val index: Int, val block: Block) : AgentRow {
        override val key = "$item:$index"
    }

    /** Several things that the agent looked at, one after the other. */
    data class Group(val tools: List<ToolCall>) : AgentRow {
        override val key = "g${tools.first().key}"
    }
}

/** Splits items into rows, and reads each text again only when it has changed. */
internal class AgentRows {
    private var known = HashMap<Long, Pair<String, List<Block>>>()

    fun of(items: List<AgentItem>): List<AgentRow> {
        val used = HashMap<Long, Pair<String, List<Block>>>()
        val rows = ArrayList<AgentRow>(items.size)
        for (item in items) {
            if (item !is AgentText || item.isThought) {
                rows += AgentRow.Entry(item)
                continue
            }
            val read = known[item.key]?.takeIf { it.first == item.text } ?: (item.text to readMarkdown(item.text))
            used[item.key] = read
            read.second.forEachIndexed { index, block -> rows += AgentRow.Part(item.key, index, block) }
        }
        known = used
        return fold(rows)
    }
}

/** Reading changes nothing, so finished steps of that kind share a row. */
private fun fold(rows: List<AgentRow>): List<AgentRow> {
    val folded = ArrayList<AgentRow>(rows.size)
    val group = ArrayList<ToolCall>()
    fun close() {
        if (group.size > 1) folded += AgentRow.Group(group.toList()) else group.mapTo(folded) { AgentRow.Entry(it) }
        group.clear()
    }
    for (row in rows) {
        val tool = (row as? AgentRow.Entry)?.item as? ToolCall
        val isReading = tool?.kind == ToolKind.Read || tool?.kind == ToolKind.Search
        if (tool != null && isReading && tool.status == ToolStatus.Done) {
            group += tool
        } else {
            close()
            folded += row
        }
    }
    close()
    return folded
}

@Composable
internal fun MessageBlock(block: Block, place: AgentPlace) {
    val colors = LaceTheme.colors
    SelectionContainer(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        when (block) {
            is Block.Paragraph -> Text(styled(block.text, place), color = colors["foreground"])
            is Block.Heading -> Text(
                text = styled(block.text, place),
                modifier = Modifier.padding(top = 8.dp),
                color = colors["foreground"],
                fontSize = if (block.level <= 2) 17.sp else 15.sp,
                fontWeight = FontWeight.Bold,
            )
            is Block.ListItem -> Row(Modifier.padding(start = 16.dp * block.depth.coerceAtMost(6))) {
                Text(block.marker, Modifier.padding(end = 8.dp), color = colors["descriptionForeground"])
                Text(styled(block.text, place), Modifier.weight(1f), color = colors["foreground"])
            }
            is Block.Quote -> Text(
                text = styled(block.text, place),
                modifier = Modifier.padding(start = 12.dp),
                color = colors["descriptionForeground"],
                fontStyle = FontStyle.Italic,
            )
            is Block.Code -> CodeBox(block.text)
            is Block.Table -> CodeBox(block.text)
            is Block.Grid -> GridTable(block, place)
            is Block.Picture -> Text(visible(block.name), color = colors["descriptionForeground"])
            Block.Rule -> HorizontalDivider(Modifier.padding(vertical = 8.dp), color = colors["sideBar.border"])
        }
    }
}

/** Lines are not wrapped, so that code keeps its shape. */
@Composable
private fun CodeBox(text: String) {
    Text(
        text = text,
        modifier = Modifier
            .fillMaxWidth()
            .background(LaceTheme.colors["editor.background"], MaterialTheme.shapes.small)
            .horizontalScroll(rememberScrollState())
            .padding(12.dp),
        color = LaceTheme.colors["editor.foreground"],
        softWrap = false,
        style = CodeStyle,
    )
}

@Composable
internal fun styled(text: RichText, place: AgentPlace): AnnotatedString {
    val colors = LaceTheme.colors
    val link = colors["textLink.foreground"]
    val code = colors["editor.background"]
    return remember(text, place, link, code) {
        buildAnnotatedString {
            append(text.text)
            for (mark in text.marks) {
                val url = mark.url
                when (mark.kind) {
                    MarkKind.Bold -> addStyle(SpanStyle(fontWeight = FontWeight.Bold), mark.start, mark.end)
                    MarkKind.Italic -> addStyle(SpanStyle(fontStyle = FontStyle.Italic), mark.start, mark.end)
                    MarkKind.Strike ->
                        addStyle(SpanStyle(textDecoration = TextDecoration.LineThrough), mark.start, mark.end)
                    MarkKind.Code ->
                        addStyle(SpanStyle(fontFamily = CodeFont, background = code), mark.start, mark.end)
                    MarkKind.Link -> if (url != null) {
                        val style = SpanStyle(color = link, textDecoration = TextDecoration.Underline)
                        addLink(
                            LinkAnnotation.Clickable(url, TextLinkStyles(style)) { place.follow(url) },
                            mark.start,
                            mark.end,
                        )
                    }
                }
            }
        }
    }
}

/** [menu] stands beside the message, in the room that shows whose message it is. */
@Composable
internal fun UserRow(message: UserMessage, menu: @Composable () -> Unit = {}) {
    val colors = LaceTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        Box(Modifier.width(40.dp)) { menu() }
        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .background(colors["input.background"], MaterialTheme.shapes.medium)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SelectionContainer { Text(visibleProse(message.text), color = colors["input.foreground"]) }
            for (name in message.attachments) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Glyph(Codicon.Link, size = 12.dp)
                    Text(
                        text = visible(name),
                        modifier = Modifier.padding(start = 4.dp),
                        color = colors["descriptionForeground"],
                        fontSize = 12.sp,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ThoughtRow(thought: AgentText) {
    var isOpen by rememberSaveable { mutableStateOf(false) }
    FoldRow(
        icon = Codicon.Comments,
        status = null,
        title = AnnotatedString(stringResource(R.string.agent_thought)),
        isOpen = isOpen,
        onToggle = { isOpen = !isOpen },
    )
    AnimatedVisibility(isOpen) {
        SelectionContainer {
            Text(
                text = visibleProse(thought.text),
                modifier = Modifier.padding(start = 40.dp, end = 16.dp, bottom = 8.dp),
                color = LaceTheme.colors["descriptionForeground"],
                fontSize = 13.sp,
            )
        }
    }
}

@Composable
internal fun GroupRow(tools: List<ToolCall>, place: AgentPlace) {
    var isOpen by rememberSaveable { mutableStateOf(false) }
    Column {
        FoldRow(
            icon = Codicon.Check,
            status = stringResource(R.string.tool_done),
            title = AnnotatedString(stringResource(R.string.tools_looked, tools.size)),
            isOpen = isOpen,
            color = LaceTheme.colors["testing.iconPassed"],
            onToggle = { isOpen = !isOpen },
        )
        AnimatedVisibility(isOpen) {
            Column(Modifier.padding(start = 16.dp)) {
                for (tool in tools) key(tool.key) { ToolRow(tool, place) }
            }
        }
    }
}

@Composable
internal fun ToolRow(tool: ToolCall, place: AgentPlace) {
    var isOpen by rememberSaveable { mutableStateOf(false) }
    val (icon, color, status) = when (tool.status) {
        ToolStatus.Waiting -> Triple(Codicon.Dot, "descriptionForeground", R.string.tool_waiting)
        ToolStatus.Running -> Triple(Codicon.Dot, "textLink.foreground", R.string.tool_running)
        ToolStatus.Done -> Triple(Codicon.Check, "testing.iconPassed", R.string.tool_done)
        ToolStatus.Failed -> Triple(Codicon.Error, "errorForeground", R.string.tool_failed)
        ToolStatus.Stopped -> Triple(Codicon.Blocked, "descriptionForeground", R.string.tool_stopped)
    }
    FoldRow(
        icon = icon,
        status = stringResource(status),
        title = toolTitle(tool, place),
        isOpen = isOpen,
        color = LaceTheme.colors[color],
        isBusy = tool.status == ToolStatus.Running,
        onToggle = { isOpen = !isOpen },
    )
    AnimatedVisibility(isOpen) {
        ToolDetails(tool, place, Modifier.padding(start = 40.dp, end = 12.dp, bottom = 8.dp))
    }
}

@Composable
internal fun FoldRow(
    icon: Codicon,
    status: String?,
    title: AnnotatedString,
    isOpen: Boolean,
    color: Color = LaceTheme.colors["icon.foreground"],
    isBusy: Boolean = false,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                onClickLabel = stringResource(if (isOpen) R.string.hide_details else R.string.show_details),
                role = Role.Button,
                onClick = onToggle,
            )
            .heightIn(min = 40.dp)
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(if (isBusy) Modifier.pulsing() else Modifier) { Glyph(icon, status, color = color) }
        Text(
            text = title,
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
            color = LaceTheme.colors["foreground"],
            fontSize = 13.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Glyph(if (isOpen) Codicon.ChevronDown else Codicon.ChevronRight, size = 12.dp)
    }
}

/** What the tool does, followed by what it does it to. */
@Composable
internal fun toolTitle(tool: ToolCall, place: AgentPlace): AnnotatedString {
    val verb = toolVerb(tool.kind)?.let { stringResource(it) }
    val target = tool.command?.let(::visible)
        ?: tool.paths.takeIf { it.isNotEmpty() }?.joinToString(", ") { place.shown(it) }
        ?: SUBJECTS.firstNotNullOfOrNull { tool.input?.text(it) }?.let(::visible)
    val title = visible(tool.title)
    val head = verb ?: title.ifEmpty { stringResource(R.string.tool_other) }
    val rest = target ?: title.takeIf { verb != null }
    val dimmed = LaceTheme.colors["descriptionForeground"]
    return buildAnnotatedString {
        append(head)
        if (rest.isNullOrEmpty()) return@buildAnnotatedString
        append(' ')
        val start = length
        append(rest)
        addStyle(SpanStyle(color = dimmed, fontFamily = CodeFont, fontSize = 12.sp), start, length)
    }
}

private val SUBJECTS = listOf("pattern", "query", "url")

@StringRes
private fun toolVerb(kind: ToolKind): Int? = when (kind) {
    ToolKind.Read -> R.string.tool_read
    ToolKind.Edit -> R.string.tool_edit
    ToolKind.Delete -> R.string.tool_delete
    ToolKind.Move -> R.string.tool_move
    ToolKind.Search -> R.string.tool_search
    ToolKind.Execute -> R.string.tool_run
    ToolKind.Fetch -> R.string.tool_fetch
    ToolKind.Think, ToolKind.Mode, ToolKind.Other -> null
}

/** Everything the tool was given and gave back: the command, the files, the changes, and the output. */
@Composable
internal fun ToolDetails(tool: ToolCall, place: AgentPlace, modifier: Modifier = Modifier) {
    val texts = tool.content.filterIsInstance<ToolContent.Text>()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        tool.command?.let { ScrollingCode(visible(it)) }
        for (part in tool.places) {
            Text(
                text = place.shown(part.path) + (part.line?.let { ":$it" } ?: ""),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) { place.openFile(part.path, part.line ?: 0) }
                    .heightIn(min = 40.dp)
                    .padding(vertical = 8.dp),
                color = LaceTheme.colors["textLink.foreground"],
                style = CodeStyle,
            )
        }
        for (diff in tool.diffs) DiffPreview(diff, place)
        for (text in texts) if (text.text.isNotBlank()) ScrollingCode(visible(text.text.trimEnd()))
        if (tool.command == null && tool.places.isEmpty() && tool.diffs.isEmpty() && texts.isEmpty()) {
            tool.input?.takeIf { it.length() > 0 }?.let { ScrollingCode(visible(it.toString(2))) }
        }
    }
}

/** Shows all of a long text in a box that scrolls, and says so while there is more below. */
@Composable
internal fun ScrollingCode(text: String) {
    val scroll = rememberScrollState()
    Column(
        Modifier
            .fillMaxWidth()
            .background(LaceTheme.colors["editor.background"], MaterialTheme.shapes.small)
            .padding(12.dp),
    ) {
        SelectionContainer {
            Text(
                text = remember(text) { shortened(text) },
                modifier = Modifier.fillMaxWidth().heightIn(max = 240.dp).verticalScroll(scroll),
                color = LaceTheme.colors["editor.foreground"],
                style = CodeStyle,
            )
        }
        if (scroll.canScrollForward) More(R.string.scroll_for_rest)
        if (text.length > MOST_SHOWN) More(R.string.output_is_longer)
    }
}

/** Laying out megabytes of output would stop the screen. */
private const val MOST_SHOWN = 50_000

private fun shortened(text: String) = if (text.length > MOST_SHOWN) text.take(MOST_SHOWN) else text

@Composable
private fun More(@StringRes text: Int) {
    Text(
        text = stringResource(text),
        modifier = Modifier.padding(top = 4.dp),
        color = LaceTheme.colors["editorWarning.foreground"],
        fontSize = 12.sp,
    )
}

private sealed interface Preview {
    data object Reading : Preview

    data object TooLarge : Preview

    data class Ready(val diff: TextDiff) : Preview
}

@Composable
private fun DiffPreview(change: ToolContent.Diff, place: AgentPlace) {
    val preview by produceState<Preview>(Preview.Reading, change) {
        val old = change.old.orEmpty()
        value = if (old.length.toLong() + change.new.length > Review.MAX_SIZE) {
            Preview.TooLarge
        } else {
            compareTexts(old.toByteArray(), change.new.toByteArray(), change.path.substringAfterLast('/'))
                ?.let(Preview::Ready) ?: Preview.TooLarge
        }
    }
    val colors = LaceTheme.colors
    Column(Modifier.fillMaxWidth().background(colors["editor.background"], MaterialTheme.shapes.small)) {
        Text(
            text = place.shown(change.path),
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { place.openFile(change.path) }
                .heightIn(min = 40.dp)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            color = colors["textLink.foreground"],
            style = CodeStyle,
        )
        when (val shown = preview) {
            Preview.Reading -> Unit
            Preview.TooLarge -> Text(
                text = stringResource(R.string.too_large_to_compare),
                modifier = Modifier.padding(12.dp),
                color = colors["descriptionForeground"],
            )
            is Preview.Ready -> DiffLines(shown.diff) { place.openFile(change.path) }
        }
    }
}

@Composable
private fun DiffLines(diff: TextDiff, onOpen: () -> Unit) {
    if (diff.lines.isEmpty()) return
    var opened by remember(diff) { mutableStateOf(emptySet<Int>()) }
    val rows = remember(diff, opened) { diffRows(diff, opened).filter { it !is DiffRow.Change } }
    val styles = tokenStyles()
    val numbers: Dp = numberWidth(diff)
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
        items(rows) { row ->
            when (row) {
                is DiffRow.Change -> Unit
                is DiffRow.Gap -> GapRow(row.count) { opened = opened + row.start }
                is DiffRow.Line -> LineRow(
                    line = diff.lines[row.index],
                    side = R.string.side_agent,
                    styles = styles,
                    numberWidth = numbers,
                    onOpen = onOpen,
                )
            }
        }
    }
}

@Composable
internal fun PlanRow(plan: Plan) {
    val colors = LaceTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .background(colors["editorWidget.background"], MaterialTheme.shapes.small)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(stringResource(R.string.agent_plan), color = colors["foreground"], fontWeight = FontWeight.Medium)
        for (entry in plan.entries) {
            val (icon, color, status) = when (entry.status) {
                PlanStatus.Waiting -> Triple(Codicon.Dot, "descriptionForeground", R.string.tool_waiting)
                PlanStatus.Running -> Triple(Codicon.ChevronRight, "textLink.foreground", R.string.tool_running)
                PlanStatus.Done -> Triple(Codicon.Check, "testing.iconPassed", R.string.tool_done)
            }
            Row {
                Glyph(icon, stringResource(status), color = colors[color])
                Text(
                    text = visibleProse(entry.text),
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                    color = colors[if (entry.status == PlanStatus.Done) "descriptionForeground" else "foreground"],
                    fontSize = 13.sp,
                )
            }
        }
    }
}

@Composable
internal fun NoteRow(note: Note) {
    val (icon, color) = when (note.level) {
        NoteLevel.Info -> Codicon.Comments to "descriptionForeground"
        NoteLevel.Warning -> Codicon.Warning to "editorWarning.foreground"
        NoteLevel.Error -> Codicon.Error to "errorForeground"
    }
    val title = note.title?.let(::visibleProse) ?: stringResource(R.string.agent_stray_output)
    Mention(icon, color, title, note.text)
}

@Composable
internal fun TurnEndRow(end: TurnEnd) {
    val text = when (end.reason) {
        "max_tokens" -> R.string.turn_out_of_tokens
        "max_turn_requests" -> R.string.turn_out_of_requests
        "refusal" -> R.string.turn_refused
        "cancelled", "stopped" -> R.string.turn_cancelled
        "not_reacting" -> R.string.turn_not_reacting
        "host_stopped", "interrupted" -> R.string.turn_interrupted
        "ended" -> R.string.turn_agent_ended
        "agent_failed" -> R.string.turn_failed
        else -> R.string.turn_ended
    }
    val isQuiet = end.reason == "cancelled" || end.reason == "stopped"
    Mention(
        icon = if (isQuiet) Codicon.Blocked else Codicon.Warning,
        color = if (isQuiet) "descriptionForeground" else "editorWarning.foreground",
        title = stringResource(text),
        text = end.message.orEmpty(),
    )
}

@Composable
internal fun UnrecordedRow(item: Unrecorded) = Mention(
    icon = Codicon.Warning,
    color = "editorWarning.foreground",
    title = stringResource(R.string.turn_not_recorded),
    text = item.reason,
)

@Composable
private fun Mention(icon: Codicon, color: String, title: String, text: String) {
    val colors = LaceTheme.colors
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Glyph(icon, color = colors[color])
        Column(Modifier.weight(1f).padding(start = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, color = colors["foreground"], fontSize = 13.sp)
            if (text.isNotBlank()) ScrollingCode(visible(text))
        }
    }
}
