package io.github.theaeltra.lacecode.workbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.theme.LaceTheme
import io.github.theaeltra.lacecode.theme.ThemeKind

/** A tap uses the theme at once. The app stays visible above the list, without a dark layer on its colors. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ThemeSheet(themes: Themes, onMore: (() -> Unit)?) {
    val colors = LaceTheme.colors
    ModalBottomSheet(onDismissRequest = { themes.isOpen = false }, scrimColor = Color.Transparent) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            Text(
                text = stringResource(R.string.color_theme),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                color = colors["foreground"],
                fontWeight = FontWeight.Medium,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .toggleable(themes.choice.followsSystem, role = Role.Switch, onValueChange = themes::followSystem)
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.follow_system), color = colors["foreground"])
                    Text(
                        text = stringResource(R.string.follow_system_help),
                        color = colors["descriptionForeground"],
                        fontSize = 12.sp,
                    )
                }
                Switch(checked = themes.choice.followsSystem, onCheckedChange = null)
            }
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp).weight(1f, fill = false)) {
                items(themes.entries, key = { it.id }) { entry ->
                    val isChosen = entry.id == themes.chosen
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(isChosen, role = Role.RadioButton) { themes.choose(entry.id) }
                            .heightIn(min = 48.dp)
                            .padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(16.dp)) { if (isChosen) Glyph(Codicon.Check) }
                        Text(entry.label, modifier = Modifier.weight(1f), color = colors["foreground"])
                        Text(stringResource(nameOf(entry.kind)), color = colors["descriptionForeground"], fontSize = 12.sp)
                    }
                }
            }
            if (onMore != null) TextAction(R.string.more_themes, Modifier.padding(horizontal = 4.dp), onClick = onMore)
        }
    }
}

private fun nameOf(kind: ThemeKind) = when {
    kind.isHighContrast -> R.string.theme_high_contrast
    kind.isLight -> R.string.theme_light
    else -> R.string.theme_dark
}
