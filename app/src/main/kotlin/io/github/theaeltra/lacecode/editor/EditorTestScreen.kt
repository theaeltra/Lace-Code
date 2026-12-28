package io.github.theaeltra.lacecode.editor

import android.view.Window
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.theme.LaceTheme
import java.util.Locale
import kotlinx.coroutines.launch

/** Tries the editor without files: samples to edit and a measurement of the frames. */
@Composable
internal fun EditorTestScreen(
    model: EditorTestViewModel,
    window: Window,
    onCopy: (String) -> Unit,
    onBack: () -> Unit,
) {
    val colors = LaceTheme.colors
    val tokens = LaceTheme.tokens
    val scope = rememberCoroutineScope()
    var editor by remember { mutableStateOf<EditorView?>(null) }
    var measuring by remember { mutableStateOf(false) }
    val document = model.document
    LaunchedEffect(model) { model.openFirst() }

    Column(
        Modifier
            .fillMaxSize()
            .background(colors["sideBar.background"])
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
        ) {
            BarButton(R.string.back, onClick = onBack)
            SamplePicker(model.sample, enabled = !measuring, onPick = model::open)
            BarButton(R.string.undo, enabled = !measuring) { editor?.run(KeyAction.Run(Command.Undo)) }
            BarButton(R.string.redo, enabled = !measuring) { editor?.run(KeyAction.Run(Command.Redo)) }
            BarButton(if (model.wrap) R.string.wrap_off else R.string.wrap_on, enabled = !measuring) {
                model.wrap = !model.wrap
            }
            BarButton(
                if (measuring) R.string.measuring else R.string.measure,
                enabled = !measuring && document != null,
            ) {
                val view = editor
                if (view != null) {
                    measuring = true
                    scope.launch {
                        try {
                            model.measurement = measureEditor(view, window)
                        } finally {
                            measuring = false
                        }
                    }
                }
            }
        }
        AndroidView(
            factory = { context -> EditorView(context, colors, tokens).also { editor = it } },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clipToBounds(),
            update = { view ->
                view.wrap = model.wrap
                view.document = document
            },
        )
        val measurement = model.measurement
        if (measurement != null) {
            val text = report(measurement, model)
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                Text(text, color = colors["foreground"], fontSize = 12.sp, lineHeight = 18.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BarButton(R.string.copy_result) { onCopy(text) }
                    BarButton(R.string.close) { model.measurement = null }
                }
            }
        }
    }
}

@Composable
private fun SamplePicker(current: EditorSample, enabled: Boolean, onPick: (EditorSample) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(
            onClick = { open = true },
            modifier = Modifier.heightIn(min = 48.dp),
            enabled = enabled,
            shape = MaterialTheme.shapes.small,
        ) { Text("${current.fileName} ▾") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            EditorSample.entries.forEach { sample ->
                DropdownMenuItem(
                    text = { Text(sample.fileName) },
                    onClick = {
                        open = false
                        onPick(sample)
                    },
                )
            }
        }
    }
}

@Composable
private fun BarButton(@StringRes label: Int, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.heightIn(min = 48.dp),
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
    ) { Text(stringResource(label)) }
}

@Composable
private fun report(measurement: EditorMeasurement, model: EditorTestViewModel): String = listOfNotNull(
    stringResource(R.string.result_file, model.sample.fileName, model.openMs, measurement.refreshRate.toInt()),
    frames(R.string.result_scrolling, measurement.scrolling),
    frames(R.string.result_typing, measurement.typing),
    measurement.latency?.let {
        stringResource(R.string.result_latency, it.count, millis(it.p50), millis(it.p95), millis(it.max))
    },
).joinToString("\n")

@Composable
private fun frames(@StringRes text: Int, stats: FrameStats) = stringResource(
    text,
    stats.count,
    millis(stats.p50),
    millis(stats.p95),
    String.format(Locale.ROOT, "%.1f", stats.slowPercent),
    stats.missed?.toString() ?: "-",
)

private fun millis(nanos: Long) = String.format(Locale.ROOT, "%.1f", nanos / 1_000_000.0)
