package io.github.theaeltra.lacecode.workbench

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import io.github.theaeltra.lacecode.theme.LaceTheme
import io.github.theaeltra.lacecode.theme.cardBorder

/** What a [TextAction] looks like where it stands. */
internal enum class ActionLook { Link, Main, Other }

internal val LocalActionLook = staticCompositionLocalOf { ActionLook.Link }

/** A dialog that looks like the cards and menus of the workbench. Its main action is a filled button. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CardDialog(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    confirmButton: @Composable () -> Unit = {},
    dismissButton: @Composable () -> Unit = {},
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    properties: DialogProperties = DialogProperties(),
) {
    BasicAlertDialog(onDismissRequest = onDismissRequest, modifier = modifier, properties = properties) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = LaceTheme.colors["menu.background"],
            contentColor = LaceTheme.colors["foreground"],
            shadowElevation = 12.dp,
            border = BorderStroke(1.dp, cardBorder("menu.background")),
        ) {
            Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 12.dp)) {
                if (title != null) {
                    val heading = TextStyle(fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold)
                    Box(Modifier.padding(bottom = 10.dp)) { ProvideTextStyle(heading) { title() } }
                }
                if (text != null) {
                    Box(Modifier.weight(1f, fill = false).padding(bottom = 12.dp)) {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium) { text() }
                    }
                }
                Actions(confirmButton, dismissButton)
            }
        }
    }
}

/** At the end of one line. When that is too narrow, the main action goes above the others. */
@Composable
private fun Actions(main: @Composable () -> Unit, others: @Composable () -> Unit) {
    Layout(
        content = {
            Box { CompositionLocalProvider(LocalActionLook provides ActionLook.Other) { others() } }
            Box { CompositionLocalProvider(LocalActionLook provides ActionLook.Main) { main() } }
        },
        modifier = Modifier.fillMaxWidth(),
    ) { (otherBox, mainBox), constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val other = otherBox.measure(loose)
        val first = mainBox.measure(loose)
        val width = constraints.maxWidth
        val gap = if (other.width > 0 && first.width > 0) 8.dp.roundToPx() else 0
        if (other.width + gap + first.width <= width) {
            val height = maxOf(other.height, first.height)
            layout(width, height) {
                other.placeRelative(width - first.width - gap - other.width, (height - other.height) / 2)
                first.placeRelative(width - first.width, (height - first.height) / 2)
            }
        } else {
            layout(width, first.height + other.height) {
                first.placeRelative(width - first.width, 0)
                other.placeRelative(width - other.width, first.height)
            }
        }
    }
}
