package io.github.theaeltra.lacecode.workbench

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.visible
import io.github.theaeltra.lacecode.agent.visibleProse
import io.github.theaeltra.lacecode.theme.LaceTheme
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/** Work and questions of extensions that do not stop the user from going on. */
@Composable
internal fun ExtensionBars(host: ExtensionHost) {
    for (work in host.work.values.sortedBy { it.id }) key(work.id) { WorkBar(host, work) }
    // The oldest first. The others wait behind it.
    val question = host.questions.firstOrNull { it is MessageQuestion && !it.isModal } as? MessageQuestion ?: return
    Column(Modifier.floating().padding(end = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SeverityGlyph(question.severity)
            Text(
                text = question.text,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(max = 160.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                color = LaceTheme.colors["foreground"],
            )
            IconAction(Codicon.Close, R.string.close) { host.answer(question, null) }
        }
        Row(Modifier.align(Alignment.End).horizontalScroll(rememberScrollState())) {
            for (action in question.actions) {
                WordAction(action) { host.answer(question, JSONObject().put("title", action)) }
            }
        }
    }
}

@Composable
private fun WorkBar(host: ExtensionHost, work: RunningWork) {
    var isShown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(1_000)
        isShown = true
    }
    if (!isShown || work.text.isEmpty()) return
    Row(Modifier.floating().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = if (work.percent == null) work.text else "${work.text} (${work.percent}%)",
            modifier = Modifier.weight(1f),
            color = LaceTheme.colors["foreground"],
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (work.canCancel) TextAction(R.string.cancel) { host.cancel(work) }
    }
}

/** A button with a word that an extension chose. */
@Composable
private fun WordAction(word: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(visibleProse(word), color = LaceTheme.colors["textLink.foreground"], maxLines = 1)
    }
}

@Composable
internal fun ExtensionDialogs(host: ExtensionHost) {
    host.menu?.let { MenuDialog(host, it) }
    when (val question = host.questions.firstOrNull { it !is MessageQuestion || it.isModal }) {
        is MessageQuestion -> key(question) { ModalMessage(host, question) }
        is PickQuestion -> key(question) { PickDialog(host, question) }
        is InputQuestion -> key(question) { InputDialog(host, question) }
        null -> Unit
    }
    host.text?.let { text -> TextDialog(text) { host.text = null } }
}

@Composable
private fun ModalMessage(host: ExtensionHost, question: MessageQuestion) {
    AlertDialog(
        onDismissRequest = { host.answer(question, null) },
        text = { Text(question.text, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                for (action in question.actions) {
                    WordAction(action) { host.answer(question, JSONObject().put("title", action)) }
                }
            }
        },
        dismissButton = { TextAction(R.string.cancel) { host.answer(question, null) } },
    )
}

@Composable
private fun PickDialog(host: ExtensionHost, question: PickQuestion) {
    val items = question.items
    var words by remember { mutableStateOf("") }
    var chosen by remember(items) {
        mutableStateOf(items.indices.filter { items[it].isPicked }.toSet())
    }
    val shown = items.withIndex().filter { (_, item) ->
        words.split(' ').all { word ->
            item.label.contains(word, ignoreCase = true) || item.description?.contains(word, ignoreCase = true) == true
        } && !(item.isSeparator && words.isNotBlank())
    }
    AlertDialog(
        onDismissRequest = { host.answer(question, null) },
        title = question.title?.let { { Text(visibleProse(it)) } },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                question.placeholder?.let { Text(visibleProse(it), color = LaceTheme.colors["descriptionForeground"]) }
                CodeField(words, R.string.filter, maxLines = 1) { words = it }
                if (question.isBusy) Loading()
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp).weight(1f, fill = false)) {
                    itemsIndexed(shown, key = { _, (index, _) -> index }) { _, (index, item) ->
                        if (item.isSeparator) {
                            Text(
                                text = item.label,
                                modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                                color = LaceTheme.colors["descriptionForeground"],
                                fontSize = 12.sp,
                            )
                        } else {
                            PickRow(item, isChosen = question.takesMany && index in chosen) {
                                if (question.takesMany) {
                                    chosen = if (index in chosen) chosen - index else chosen + index
                                } else {
                                    host.answer(question, JSONArray().put(index))
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (question.takesMany) {
                TextAction(R.string.done) { host.answer(question, JSONArray(chosen.sorted())) }
            }
        },
        dismissButton = { TextAction(R.string.cancel) { host.answer(question, null) } },
    )
}

@Composable
private fun PickRow(item: PickItem, isChosen: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (isChosen) Box(Modifier.size(16.dp)) { Glyph(Codicon.Check, stringResource(R.string.marked)) }
        Column {
            Text(item.label, color = LaceTheme.colors["foreground"])
            val more = listOfNotNull(item.description, item.detail).filter { it.isNotEmpty() }
            if (more.isNotEmpty()) {
                Text(more.joinToString("\n"), color = LaceTheme.colors["descriptionForeground"], fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun InputDialog(host: ExtensionHost, question: InputQuestion) {
    var value by remember { mutableStateOf(question.value) }
    AlertDialog(
        onDismissRequest = { host.answer(question, null) },
        title = question.title?.let { { Text(visibleProse(it)) } },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                question.prompt?.let { Text(visibleProse(it)) }
                CodeField(value, R.string.answer, maxLines = 1, isSecret = question.isSecret) { value = it }
                question.problem?.let { Text(visibleProse(it), color = LaceTheme.colors["errorForeground"]) }
            }
        },
        confirmButton = { TextAction(R.string.done) { host.answer(question, value) } },
        dismissButton = { TextAction(R.string.cancel) { host.answer(question, null) } },
    )
}

@Composable
private fun TextDialog(text: ShownText, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(text.title) },
        text = {
            // The end is what matters in an output, and very long texts would be slow to draw.
            val lines = remember(text) { visible(text.text.takeLast(MOST_TEXT)).lines() }
            if (text.text.isBlank()) {
                Text(stringResource(R.string.nothing_printed))
            } else {
                SelectionContainer {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
                        itemsIndexed(lines) { _, line -> Text(line, style = CodeStyle) }
                    }
                }
            }
        },
        confirmButton = { TextAction(R.string.close, onClick = onClose) },
    )
}

@Composable
private fun MenuDialog(host: ExtensionHost, menu: ShownMenu) {
    AlertDialog(
        onDismissRequest = { host.menu = null },
        title = { Text(menu.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
                itemsIndexed(menu.entries) { _, entry ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) {
                                host.menu = null
                                host.run(entry.command)
                            }
                            .heightIn(min = 48.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Text(entry.title, color = LaceTheme.colors["foreground"])
                    }
                }
            }
        },
        confirmButton = { TextAction(R.string.cancel) { host.menu = null } },
    )
}

private const val MOST_TEXT = 100_000

/** What extensions show in the status bar. */
@Composable
internal fun StatusItems(host: ExtensionHost, color: Color) {
    for (item in host.status.take(3)) {
        key(item.id) {
            Text(
                text = item.text,
                modifier = Modifier
                    .widthIn(max = 160.dp)
                    .then(
                        if (item.canClick) Modifier.clickable(role = Role.Button) { host.click(item) } else Modifier,
                    ),
                color = color,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The same with enough room for a finger, and with what it means. */
@Composable
internal fun StatusRows(host: ExtensionHost, onDone: () -> Unit) {
    for (item in host.status) {
        key(item.id) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = item.canClick, role = Role.Button) {
                        onDone()
                        host.click(item)
                    }
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(item.text, color = LaceTheme.colors["foreground"])
                item.tooltip?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        text = it,
                        color = LaceTheme.colors["descriptionForeground"],
                        fontSize = 12.sp,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** Asks before the program of an extension runs for the first time. */
@Composable
internal fun TurnOnDialog(programs: Programs, program: Program) {
    val close = { programs.asking = null }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.turn_on_question, program.manifest.title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.turn_on_from, program.manifest.publisher), fontWeight = FontWeight.Medium)
                Text(stringResource(R.string.turn_on_explained))
            }
        },
        confirmButton = {
            TextAction(R.string.turn_on) {
                close()
                programs.turnOn(program.id)
            }
        },
        dismissButton = { TextAction(R.string.not_now, onClick = close) },
    )
}

@Composable
internal fun CloneExtensionDialog(workbench: Workbench) {
    var address by remember { mutableStateOf("") }
    val close = { workbench.isExtensionCloneOpen = false }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.clone_extension)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CodeField(address, R.string.repository_address, maxLines = 3) { address = it.replace("\n", "") }
                Hint(R.string.clone_extension_help)
            }
        },
        confirmButton = {
            TextAction(R.string.install, enabled = repositoryName(address) != null) {
                close()
                workbench.programs.clone(address.trim())
            }
        },
        dismissButton = { TextAction(R.string.cancel, onClick = close) },
    )
}
