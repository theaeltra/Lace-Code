package io.github.theaeltra.lacecode.workbench

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.agent.visible
import io.github.theaeltra.lacecode.language.SNIPPET_KIND
import io.github.theaeltra.lacecode.language.Signature
import io.github.theaeltra.lacecode.language.Suggestion
import io.github.theaeltra.lacecode.theme.LaceTheme
import kotlin.math.roundToInt

private val RowHeight = 40.dp
private const val MOST_ROWS = 5

/** Lies over the editor and lets touches through where nothing is shown. */
@Composable
internal fun SuggestionLayer(suggestions: Suggestions) {
    val anchor = suggestions.anchor ?: return
    val items = suggestions.shown
    val signature = suggestions.signature
    if (items.isEmpty() && signature == null) return
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val top = with(density) { anchor.top.toDp() }
        val bottom = with(density) { anchor.bottom.toDp() }
        val width = minOf(maxWidth - 16.dp, 360.dp)
        val x = with(density) { anchor.x.toDp() }.coerceIn(8.dp, maxOf(8.dp, maxWidth - width - 8.dp))
        val below = maxHeight - bottom - 4.dp
        val wanted = RowHeight * minOf(items.size, MOST_ROWS)
        val isBelow = below >= minOf(wanted, RowHeight * 2) || below >= top
        if (items.isNotEmpty()) {
            val height = minOf(wanted, if (isBelow) below else top - 4.dp)
            if (height >= RowHeight) {
                val y = if (isBelow) bottom + 2.dp else top - height - 2.dp
                SuggestionList(suggestions, items, Modifier.place(x, y).width(width).height(height))
            }
        }
        // The other side of the row, so that both can be read.
        if (signature != null) {
            val isAbove = items.isEmpty() || isBelow
            val y = if (isAbove && top >= RowHeight) top - RowHeight else bottom + 2.dp
            if (items.isEmpty() || !isBelow || top >= RowHeight) {
                SignatureLine(signature, Modifier.place(8.dp, y).widthIn(max = maxWidth - 16.dp))
            }
        }
    }
}

private fun Modifier.place(x: Dp, y: Dp) = offset { IntOffset(x.toPx().roundToInt(), y.toPx().roundToInt()) }

@Composable
private fun Modifier.widget() = this
    .border(1.dp, LaceTheme.colors["input.border"], MaterialTheme.shapes.small)
    .background(LaceTheme.colors["editorWidget.background"], MaterialTheme.shapes.small)

@Composable
private fun SuggestionList(suggestions: Suggestions, items: List<Suggestion>, modifier: Modifier) {
    val list = rememberLazyListState()
    val selected = suggestions.selected
    LaunchedEffect(items, selected) {
        val seen = list.layoutInfo.visibleItemsInfo
        val isSeen = seen.any { it.index == selected && it.offset >= 0 && it.offset + it.size <= list.layoutInfo.viewportEndOffset }
        if (!isSeen) list.scrollToItem(selected)
    }
    LazyColumn(modifier.widget(), state = list) {
        itemsIndexed(items) { index, item ->
            SuggestionRow(item, isSelected = index == selected) { suggestions.accept(item) }
        }
    }
}

@Composable
private fun SuggestionRow(item: Suggestion, isSelected: Boolean, onClick: () -> Unit) {
    val colors = LaceTheme.colors
    val background = if (isSelected) colors["list.activeSelectionBackground"] else colors["editorWidget.background"]
    val foreground = colors[if (isSelected) "list.activeSelectionForeground" else "foreground"]
    val dimmed = if (isSelected) foreground else colors["descriptionForeground"]
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(RowHeight)
            .background(background)
            .semantics { selected = isSelected }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(suggestionIcon(item.kind), color = foreground)
        Text(
            text = buildAnnotatedString {
                append(visible(item.label))
                item.suffix?.let { withStyle(SpanStyle(color = dimmed)) { append(visible(it)) } }
            },
            modifier = Modifier.weight(1f, fill = item.detail == null),
            color = foreground,
            fontSize = 13.sp,
            fontFamily = CodeFont,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        item.detail?.let {
            Text(
                text = visible(it.lineSequence().first()),
                modifier = Modifier.weight(1f),
                color = dimmed,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SignatureLine(signature: Signature, modifier: Modifier) {
    val colors = LaceTheme.colors
    Text(
        text = buildAnnotatedString {
            append(signature.label.replace('\n', ' '))
            signature.active?.let {
                addStyle(SpanStyle(color = colors["textLink.foreground"], fontWeight = FontWeight.Bold), it.first, it.last + 1)
            }
        },
        modifier = modifier.widget().padding(horizontal = 8.dp, vertical = 6.dp),
        color = colors["foreground"],
        fontSize = 12.sp,
        fontFamily = CodeFont,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** By the numbers of the protocol. */
private fun suggestionIcon(kind: Int) = when (kind) {
    2, 3, 4 -> Codicon.SymbolMethod
    5 -> Codicon.SymbolField
    6 -> Codicon.SymbolVariable
    7 -> Codicon.SymbolClass
    8 -> Codicon.SymbolInterface
    9 -> Codicon.SymbolModule
    10 -> Codicon.SymbolProperty
    12, 21 -> Codicon.SymbolConstant
    13 -> Codicon.SymbolEnum
    SNIPPET_KIND -> Codicon.Snippet
    17 -> Codicon.File
    19 -> Codicon.Folder
    20 -> Codicon.SymbolEnumMember
    22 -> Codicon.SymbolStruct
    else -> Codicon.SymbolText
}
