package io.github.theaeltra.lacecode.workbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.editor.EditorView
import io.github.theaeltra.lacecode.theme.LaceTheme
import kotlinx.coroutines.delay

@Composable
internal fun EditorPane(workbench: Workbench, project: Project, modifier: Modifier = Modifier) {
    val editors = project.editors
    val file = editors.active
    val colors = LaceTheme.colors
    val tokens = LaceTheme.tokens

    Column(modifier.background(colors["editor.background"])) {
        if (file != null) ConflictBanner(workbench, editors, file)
        if (file?.text != null && workbench.find.isOpen) FindBar(workbench.find)
        Box(Modifier.fillMaxWidth().weight(1f)) {
            if (editors.open.isEmpty()) {
                NoOpenFiles(workbench)
                return@Box
            }
            // Read here, so that a reload from outside runs the update below.
            val revision = file?.revision
            val content = file?.content
            val isRendered = file?.isRendered == true
            key(colors) {
                AndroidView(
                    factory = { context -> EditorView(context, colors, tokens) },
                    modifier = Modifier.fillMaxSize().clipToBounds(),
                    onRelease = workbench::release,
                    update = { view ->
                        view.tag = revision to content
                        // Keys must not reach a text that the user does not see.
                        view.isFocusable = !isRendered
                        view.isFocusableInTouchMode = !isRendered
                        workbench.show(view, file)
                    },
                )
            }
            if (!isRendered) SuggestionLayer(workbench.suggestions)
            when (content) {
                Content.Waiting, Content.Loading -> Cover { Loading() }
                is Content.Problem -> Cover {
                    Text(
                        text = content.message.text(),
                        color = colors["foreground"],
                        textAlign = TextAlign.Center,
                    )
                    if (content.canRetry) {
                        PanelButton(R.string.try_again) { file?.let { editors.load(it) } }
                    }
                }
                is Content.Ready -> if (isRendered && file != null) {
                    key(file) { MarkdownPreview(workbench, project, file, Modifier.matchParentSize()) }
                }
                null -> Unit
            }
        }
    }
}

/** Hides the editor and keeps touches away from it. */
@Composable
private fun BoxScope.Cover(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .matchParentSize()
            .background(LaceTheme.colors["editor.background"])
            .pointerInput(Unit) {}
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
        content = content,
    )
}

/** Shown only after a moment, because most files open faster than that. */
@Composable
internal fun Loading() {
    var isSlow by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(300)
        isSlow = true
    }
    if (isSlow) CircularProgressIndicator()
}

@Composable
private fun BoxScope.NoOpenFiles(workbench: Workbench) {
    Column(
        modifier = Modifier.align(Alignment.Center).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.no_open_files),
            color = LaceTheme.colors["descriptionForeground"],
            textAlign = TextAlign.Center,
        )
        PanelButton(R.string.show_explorer) { workbench.showSideBar(SideView.Explorer) }
    }
}

@Composable
private fun ConflictBanner(workbench: Workbench, editors: Editors, file: OpenFile) {
    val conflict = file.conflict ?: return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(LaceTheme.colors["inputValidation.warningBackground"])
            .padding(start = 16.dp, top = 8.dp, end = 8.dp),
    ) {
        Text(
            text = stringResource(
                when (conflict) {
                    Conflict.Changed -> R.string.conflict_changed
                    Conflict.Deleted -> R.string.conflict_deleted
                },
            ),
            color = LaceTheme.colors["foreground"],
        )
        Row(modifier = Modifier.align(Alignment.End)) {
            when (conflict) {
                Conflict.Changed -> {
                    TextAction(R.string.compare) { workbench.compare(file) }
                    TextAction(R.string.use_disk) { editors.useDisk(file) }
                    TextAction(R.string.keep_mine) { editors.keepMine(file) }
                }
                Conflict.Deleted -> TextAction(R.string.save) { editors.keepMine(file) }
            }
        }
    }
}

@Composable
internal fun TextAction(
    label: Int,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val look = LocalActionLook.current
    if (look == ActionLook.Main) return PanelButton(label, modifier, enabled, onClick)
    TextButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp),
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
    ) {
        val color = LaceTheme.colors[if (look == ActionLook.Other) "foreground" else "textLink.foreground"]
        Text(text = stringResource(label), color = color.copy(alpha = if (enabled) 1f else 0.4f))
    }
}
