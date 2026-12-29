package io.github.theaeltra.lacecode.workbench

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.editor.CodeSymbol
import io.github.theaeltra.lacecode.editor.findSymbols
import io.github.theaeltra.lacecode.host.FoundFile
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.theme.LaceTheme
import kotlinx.coroutines.flow.first

/** Deeper symbols would leave no room for their names. */
private const val MAX_INDENT = 6

private class Choice(
    val key: String,
    val title: AnnotatedString,
    val detail: AnnotatedString? = null,
    val shortcut: String? = null,
    val icon: Codicon? = null,
    /** Shown with the icon of this file instead. */
    val file: HostPath? = null,
    val indent: Int = 0,
    val run: () -> Unit,
)

/** Files, commands, symbols, and lines at the top of the screen. A tap beside it closes it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun QuickOpen(workbench: Workbench, quick: QuickInput) {
    val colors = LaceTheme.colors
    val keyboard = LocalSoftwareKeyboardController.current
    val isImeVisible = WindowInsets.isImeVisible
    val hadKeyboard = remember(quick) { isImeVisible }
    val close = {
        workbench.closeQuick()
        if (!hadKeyboard) keyboard?.hide()
    }
    val choose = { choice: Choice ->
        close()
        choice.run()
    }
    val query = parseQuick(quick.text.text)
    val choices = when (query) {
        is QuickQuery.Commands -> commandChoices(workbench, query.words)
        is QuickQuery.Symbols -> symbolChoices(workbench, quick.symbols.orEmpty(), query.name)
        is QuickQuery.Line -> lineChoices(workbench, query)
        is QuickQuery.Files -> quick.root?.let { root ->
            quick.files.map { file -> fileChoice(file, root) { workbench.openAt(file.path, query.line, query.column) } }
        }.orEmpty()
    }
    val selected = quick.selected.coerceIn(0, maxOf(0, choices.lastIndex))

    BackHandler(onBack = close)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(quick) { detectTapGestures { close() } }
            .padding(8.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 600.dp)
                .fillMaxWidth()
                .border(1.dp, colors["notifications.border"], MaterialTheme.shapes.medium)
                .background(colors["editorWidget.background"], MaterialTheme.shapes.medium)
                .pointerInput(Unit) { detectTapGestures { } }
                .padding(8.dp),
        ) {
            Input(
                quick = quick,
                onEnter = { choices.getOrNull(selected)?.let(choose) },
                onKey = { key ->
                    when (key) {
                        Key.Escape -> close()
                        Key.DirectionDown -> if (choices.isNotEmpty()) quick.selected = (selected + 1) % choices.size
                        Key.DirectionUp ->
                            if (choices.isNotEmpty()) quick.selected = Math.floorMod(selected - 1, choices.size)
                        else -> return@Input false
                    }
                    true
                },
            )
            val note = when {
                query is QuickQuery.Commands && choices.isEmpty() -> stringResource(R.string.no_commands)
                query is QuickQuery.Symbols && choices.isEmpty() -> when {
                    workbench.document == null -> stringResource(R.string.no_open_files)
                    quick.symbols == null -> null
                    else -> stringResource(R.string.no_symbols)
                }
                query is QuickQuery.Line && choices.isEmpty() ->
                    workbench.document?.let { stringResource(R.string.type_a_line, it.lineCount) }
                        ?: stringResource(R.string.no_open_files)
                query is QuickQuery.Files && quick.root != null -> when {
                    quick.problem != null -> quick.problem?.text()
                    quick.isLoading && choices.isEmpty() -> stringResource(R.string.looking_for_files)
                    choices.isEmpty() -> stringResource(R.string.no_files_found)
                    else -> null
                }
                query is QuickQuery.Files -> stringResource(R.string.type_for_commands)
                else -> null
            }
            if (note != null) {
                Text(note, Modifier.padding(horizontal = 8.dp, vertical = 12.dp), colors["descriptionForeground"])
            }
            val list = rememberLazyListState()
            LaunchedEffect(selected, quick.text.text) {
                val visible = list.layoutInfo.visibleItemsInfo
                val isWhole = visible.any { item ->
                    item.index == selected && item.offset >= 0 &&
                        item.offset + item.size <= list.layoutInfo.viewportEndOffset
                }
                if (choices.isNotEmpty() && !isWhole) list.scrollToItem(selected)
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).padding(top = 4.dp), list) {
                itemsIndexed(choices, key = { _, choice -> choice.key }) { index, choice ->
                    ChoiceRow(choice, index == selected) { choose(choice) }
                }
            }
        }
    }
}

@Composable
private fun Input(quick: QuickInput, onEnter: () -> Unit, onKey: (Key) -> Boolean) {
    val colors = LaceTheme.colors
    val focus = remember { FocusRequester() }
    val window = LocalWindowInfo.current
    val keyboard = LocalSoftwareKeyboardController.current
    val hint = stringResource(if (quick.root != null) R.string.quick_open_hint else R.string.command_palette)
    LaunchedEffect(quick) {
        // Opened from a menu, the menu still has the focus and the keyboard would not come.
        snapshotFlow { window.isWindowFocused }.first { it }
        focus.requestFocus()
        keyboard?.show()
    }
    BasicTextField(
        value = quick.text,
        onValueChange = quick::onTyped,
        modifier = Modifier
            .fillMaxWidth()
            .background(colors["input.background"], MaterialTheme.shapes.small)
            .padding(12.dp)
            .focusRequester(focus)
            .onPreviewKeyEvent { it.type == KeyEventType.KeyDown && onKey(it.key) }
            .semantics { contentDescription = hint },
        textStyle = TextStyle(color = colors["input.foreground"], fontSize = 14.sp),
        cursorBrush = SolidColor(colors["editorCursor.foreground"]),
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Go,
        ),
        keyboardActions = KeyboardActions(onGo = { onEnter() }),
        decorationBox = { field ->
            Box {
                if (quick.text.text.isEmpty()) {
                    Text(
                        text = hint,
                        color = colors["descriptionForeground"],
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                field()
            }
        },
    )
}

@Composable
private fun ChoiceRow(choice: Choice, isSelected: Boolean, onClick: () -> Unit) {
    val colors = LaceTheme.colors
    val background = if (isSelected) colors["list.inactiveSelectionBackground"] else Color.Transparent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .background(background, MaterialTheme.shapes.small)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { selected = isSelected }
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .padding(start = 16.dp * minOf(choice.indent, MAX_INDENT)),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        choice.icon?.let { Glyph(it) }
        choice.file?.let { FileIcon(it.name, it.parent?.name) }
        Column(Modifier.weight(1f)) {
            Text(choice.title, color = colors["foreground"])
            choice.detail?.let {
                Text(
                    text = it,
                    color = colors["descriptionForeground"],
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.StartEllipsis,
                )
            }
        }
        choice.shortcut?.let { Text(it, color = colors["descriptionForeground"], fontSize = 12.sp) }
    }
}

@Composable
private fun commandChoices(workbench: Workbench, words: List<String>): List<Choice> {
    val choices = mutableListOf<Choice>()
    for (command in workbench.commands) {
        if (!command.isInPalette || !command.isEnabled()) continue
        val title = stringResource(command.title)
        if (words.any { !title.contains(it, ignoreCase = true) }) continue
        choices += Choice(
            key = command.id,
            title = AnnotatedString(title),
            shortcut = command.shortcut?.label,
            run = command.run,
        )
    }
    val host = workbench.project?.extensionHost ?: return choices
    for (command in host.commands) {
        if (!command.isEnabled || words.any { !command.label.contains(it, ignoreCase = true) }) continue
        choices += Choice(
            key = "extension:${command.id}",
            title = AnnotatedString(command.label),
            shortcut = command.key?.let(::shortcutOf)?.label,
            run = { host.run(command.id) },
        )
    }
    return choices
}

@Composable
private fun symbolChoices(workbench: Workbench, symbols: List<CodeSymbol>, name: String): List<Choice> {
    val strong = SpanStyle(color = LaceTheme.colors["textLink.foreground"], fontWeight = FontWeight.Bold)
    return remember(symbols, name, strong) {
        findSymbols(symbols, name).map { found ->
            val symbol = found.symbol
            Choice(
                key = "symbol-${found.index}",
                title = marked(symbol.name, 0, symbol.name.length, found.matches, strong),
                detail = if (name.isEmpty()) null else found.inside?.let { AnnotatedString(it) },
                icon = symbolIcon(symbol.kind),
                indent = if (name.isEmpty()) symbol.depth else 0,
            ) { workbench.goTo(symbol.line, symbol.column) }
        }
    }
}

@Composable
private fun lineChoices(workbench: Workbench, query: QuickQuery.Line): List<Choice> {
    if (query.line == 0 || workbench.document == null) return emptyList()
    val title = stringResource(R.string.go_to_line_number, query.line)
    return listOf(Choice("line", AnnotatedString(title)) { workbench.goTo(query.line, query.column) })
}

@Composable
private fun fileChoice(file: FoundFile, root: HostPath, onOpen: () -> Unit): Choice {
    val path = HostText.display(file.path.relativeTo(root))
    val start = path.lastIndexOf('/') + 1
    val strong = SpanStyle(color = LaceTheme.colors["textLink.foreground"], fontWeight = FontWeight.Bold)
    return Choice(
        key = file.path.text,
        title = marked(path, start, path.length, file.matches, strong),
        detail = if (start > 1) marked(path, 0, start - 1, file.matches, strong) else null,
        file = file.path,
        run = onOpen,
    )
}

private fun marked(text: String, start: Int, end: Int, matches: List<Int>, style: SpanStyle) = buildAnnotatedString {
    append(text.substring(start, end))
    for (match in matches) if (match in start until end) addStyle(style, match - start, match - start + 1)
}
