package io.github.theaeltra.lacecode.workbench

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.theme.LaceTheme
import io.github.theaeltra.lacecode.theme.cardBorder

/** A menu that looks like the cards of the workbench. [offset] moves it away from the button that opens it. */
@Composable
internal fun Menu(
    isOpen: Boolean,
    onClose: () -> Unit,
    offset: DpOffset = DpOffset.Zero,
    content: @Composable ColumnScope.() -> Unit,
) {
    DropdownMenu(
        expanded = isOpen,
        onDismissRequest = onClose,
        offset = offset,
        shape = MaterialTheme.shapes.medium,
        containerColor = LaceTheme.colors["menu.background"],
        tonalElevation = 0.dp,
        shadowElevation = 8.dp,
        border = BorderStroke(1.dp, cardBorder("menu.background")),
        content = content,
    )
}

@Composable
internal fun MenuEntry(
    @StringRes label: Int,
    shortcut: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    DropdownMenuItem(
        text = { Text(stringResource(label), fontSize = 14.sp, lineHeight = 20.sp) },
        onClick = onClick,
        modifier = Modifier.padding(horizontal = 6.dp).clip(MaterialTheme.shapes.small),
        trailingIcon = shortcut?.let {
            {
                val color = LaceTheme.colors["descriptionForeground"]
                Text(
                    text = it,
                    color = if (enabled) color else color.copy(alpha = 0.4f),
                    fontSize = 12.sp,
                )
            }
        },
        enabled = enabled,
        contentPadding = PaddingValues(horizontal = 10.dp),
    )
}

/** Between two groups of a menu. */
@Composable
internal fun MenuLine() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        color = cardBorder("menu.background"),
    )
}

/** A menu of registered commands, with a line between the groups. */
@Composable
internal fun CommandMenu(
    workbench: Workbench,
    isOpen: Boolean,
    onClose: () -> Unit,
    groups: List<List<String>>,
    offset: DpOffset = DpOffset.Zero,
) {
    Menu(isOpen, onClose, offset) {
        val known = groups
            .map { ids -> ids.mapNotNull { id -> workbench.commands.find { it.id == id } } }
            .filter { it.isNotEmpty() }
        known.forEachIndexed { index, commands ->
            if (index > 0) MenuLine()
            for (command in commands) {
                MenuEntry(command.title, command.shortcut?.label, command.isEnabled()) {
                    onClose()
                    command.run()
                }
            }
        }
    }
}
