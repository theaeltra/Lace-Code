package io.github.theaeltra.lacecode.workbench

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.visibleProse
import io.github.theaeltra.lacecode.extension.Snippet
import io.github.theaeltra.lacecode.theme.LaceTheme

/** The snippets for the language of the open file. */
@Composable
internal fun SnippetDialog(workbench: Workbench) {
    var words by remember { mutableStateOf("") }
    val close = { workbench.isSnippetsOpen = false }
    val all = workbench.snippets
    val found = remember(all, words) { all.filter { matches(it, words) } }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.insert_snippet)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (all.isEmpty()) {
                    Hint(R.string.no_snippets)
                } else {
                    CodeField(words, R.string.search_snippets, maxLines = 1) { words = it.replace("\n", "") }
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                        items(found) { snippet ->
                            Entry(snippet) {
                                close()
                                workbench.insertSnippet(snippet)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextAction(R.string.close, onClick = close) },
    )
}

internal fun matches(snippet: Snippet, words: String): Boolean {
    val text = (snippet.prefixes + snippet.name + snippet.description.orEmpty()).joinToString(" ")
    return words.split(' ').all { text.contains(it, ignoreCase = true) }
}

@Composable
private fun Entry(snippet: Snippet, onInsert: () -> Unit) = Column(
    modifier = Modifier
        .fillMaxWidth()
        .clickable(role = Role.Button, onClick = onInsert)
        .heightIn(min = 48.dp)
        .padding(vertical = 4.dp),
    verticalArrangement = Arrangement.Center,
) {
    if (snippet.prefixes.isNotEmpty()) {
        Text(
            text = visibleProse(snippet.prefixes.joinToString()),
            color = LaceTheme.colors["foreground"],
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    Text(
        text = visibleProse(snippet.description ?: snippet.name),
        color = LaceTheme.colors["descriptionForeground"],
        fontSize = 12.sp,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}
