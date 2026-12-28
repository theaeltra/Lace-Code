package io.github.theaeltra.lacecode.workbench

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.editor.SearchQuery
import io.github.theaeltra.lacecode.theme.LaceTheme
import kotlinx.coroutines.flow.first

/** Above the text, so that it never covers a match. */
@Composable
internal fun FindBar(find: Find) {
    BackHandler { find.close() }
    BoxWithConstraints(Modifier.fillMaxWidth().background(LaceTheme.colors["editorWidget.background"])) {
        val isNarrow = maxWidth < 480.dp
        Column(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconAction(
                    icon = if (find.isReplacing) Codicon.ChevronDown else Codicon.ChevronRight,
                    label = if (find.isReplacing) R.string.hide_replace else R.string.show_replace,
                    width = 36.dp,
                ) { find.isReplacing = !find.isReplacing }
                FindField(find, Modifier.weight(1f))
                if (!isNarrow) {
                    QueryToggles(find.query, find::change)
                    Status(find, Modifier.widthIn(max = 200.dp))
                }
                val hasMatches = find.count > 0
                IconAction(Codicon.ArrowUp, R.string.find_previous, width = 40.dp, enabled = hasMatches) {
                    find.previous()
                }
                IconAction(Codicon.ArrowDown, R.string.find_next, width = 40.dp, enabled = hasMatches) { find.next() }
                IconAction(Codicon.Close, R.string.close, width = 40.dp) { find.close() }
            }
            if (isNarrow) {
                Row(Modifier.padding(start = 36.dp), verticalAlignment = Alignment.CenterVertically) {
                    QueryToggles(find.query, find::change)
                    Status(find, Modifier.weight(1f))
                }
            }
            if (find.isReplacing) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    QueryField(
                        value = find.replacement,
                        label = R.string.replace_with,
                        onValueChange = { find.replacement = it },
                        onEnter = find::replace,
                        onKey = { onKey(find, it) },
                        modifier = Modifier.weight(1f).padding(start = 36.dp),
                    )
                    val canReplace = find.count > 0
                    IconAction(Codicon.Replace, R.string.replace_one, width = 40.dp, enabled = canReplace) {
                        find.replace()
                    }
                    IconAction(Codicon.ReplaceAll, R.string.replace_all, width = 40.dp, enabled = canReplace) {
                        find.replaceAll()
                    }
                }
            }
        }
    }
}

@Composable
private fun FindField(find: Find, modifier: Modifier) {
    val focus = remember { FocusRequester() }
    TakeFocus(find.wantsFocus, focus) { find.wantsFocus = false }
    QueryField(
        value = find.text,
        label = R.string.find,
        onValueChange = find::onTyped,
        onEnter = find::next,
        onKey = { event ->
            if (event.key == Key.Enter && event.isShiftPressed) {
                find.previous()
                true
            } else {
                onKey(find, event)
            }
        },
        modifier = modifier.focusRequester(focus),
        isWrong = find.problem != null,
    )
}

private fun onKey(find: Find, event: KeyEvent): Boolean {
    if (event.key == Key.Escape) find.close() else find.change(toggled(find.query, event) ?: return false)
    return true
}

/** Gives [focus] the focus and the keyboard when it [isWanted]. */
@Composable
internal fun TakeFocus(isWanted: Boolean, focus: FocusRequester, onDone: () -> Unit) {
    val window = LocalWindowInfo.current
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(isWanted) {
        if (!isWanted) return@LaunchedEffect
        // Opened from a menu, the menu still has the focus and the keyboard would not come.
        snapshotFlow { window.isWindowFocused }.first { it }
        focus.requestFocus()
        keyboard?.show()
        onDone()
    }
}

/** What Alt with a letter changes, or null for other keys. */
internal fun toggled(query: SearchQuery, event: KeyEvent): SearchQuery? = when {
    !event.isAltPressed -> null
    event.key == Key.C -> query.copy(matchCase = !query.matchCase)
    event.key == Key.W -> query.copy(isWord = !query.isWord)
    event.key == Key.R -> query.copy(isRegex = !query.isRegex)
    else -> null
}

@Composable
internal fun QueryToggles(query: SearchQuery, onChange: (SearchQuery) -> Unit) {
    Toggle(Codicon.CaseSensitive, R.string.match_case, query.matchCase) { onChange(query.copy(matchCase = it)) }
    Toggle(Codicon.WholeWord, R.string.whole_word, query.isWord) { onChange(query.copy(isWord = it)) }
    Toggle(Codicon.Regex, R.string.use_regex, query.isRegex) { onChange(query.copy(isRegex = it)) }
}

@Composable
internal fun Toggle(icon: Codicon, @StringRes label: Int, isOn: Boolean, onChange: (Boolean) -> Unit) {
    val background = if (isOn) LaceTheme.colors["inputOption.activeBackground"] else Color.Transparent
    Box(
        modifier = Modifier
            .size(width = 40.dp, height = 48.dp)
            .toggleable(isOn, role = Role.Switch, onValueChange = onChange),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.background(background, MaterialTheme.shapes.small).padding(4.dp)) {
            Glyph(icon, stringResource(label), size = 20.dp)
        }
    }
}

@Composable
private fun Status(find: Find, modifier: Modifier) {
    val problem = find.problem
    val hasNothing = problem == null && find.count == 0
    Text(
        text = when {
            find.query.text.isEmpty() -> ""
            problem != null -> stringResource(R.string.wrong_regex, problem)
            hasNothing -> stringResource(R.string.no_matches)
            find.index >= 0 -> stringResource(R.string.match_of, find.index + 1, find.count)
            else -> stringResource(R.string.match_count, find.count)
        },
        modifier = modifier.padding(horizontal = 8.dp),
        color = LaceTheme.colors[if (problem != null || hasNothing) "errorForeground" else "descriptionForeground"],
        fontSize = 12.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun QueryField(
    value: TextFieldValue,
    @StringRes label: Int,
    onValueChange: (TextFieldValue) -> Unit,
    onEnter: () -> Unit,
    onKey: (KeyEvent) -> Boolean,
    modifier: Modifier = Modifier,
    isWrong: Boolean = false,
) {
    val colors = LaceTheme.colors
    val name = stringResource(label)
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier
            .border(1.dp, colors[if (isWrong) "errorForeground" else "input.border"], MaterialTheme.shapes.small)
            .background(colors["input.background"], MaterialTheme.shapes.small)
            .padding(horizontal = 8.dp, vertical = 8.dp)
            .onPreviewKeyEvent { it.type == KeyEventType.KeyDown && onKey(it) }
            .semantics { contentDescription = name },
        textStyle = TextStyle(color = colors["input.foreground"], fontSize = 14.sp),
        cursorBrush = SolidColor(colors["editorCursor.foreground"]),
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Search,
        ),
        keyboardActions = KeyboardActions(onSearch = { onEnter() }),
        decorationBox = { field ->
            Box {
                if (value.text.isEmpty()) Text(name, color = colors["descriptionForeground"], maxLines = 1)
                field()
            }
        },
    )
}
