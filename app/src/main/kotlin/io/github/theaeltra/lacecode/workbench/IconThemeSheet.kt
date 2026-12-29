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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.visibleProse
import io.github.theaeltra.lacecode.theme.LaceTheme

/** A tap uses the icons at once. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun IconThemeSheet(themes: IconThemes, onMore: (() -> Unit)?) {
    ModalBottomSheet(onDismissRequest = { themes.isOpen = false }, scrimColor = Color.Transparent) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            Text(
                text = stringResource(R.string.file_icon_theme),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                color = LaceTheme.colors["foreground"],
                fontWeight = FontWeight.Medium,
            )
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp).weight(1f, fill = false)) {
                item(key = "lace") {
                    Choice(stringResource(R.string.own_icons), themes.chosen == null) { themes.choose(null) }
                }
                items(themes.entries, key = { it.id }) { entry ->
                    Choice(visibleProse(entry.label), themes.chosen == entry.id) { themes.choose(entry.id) }
                }
            }
            if (onMore != null) {
                TextAction(R.string.more_icon_themes, Modifier.padding(horizontal = 4.dp), onClick = onMore)
            }
        }
    }
}

@Composable
private fun Choice(label: String, isChosen: Boolean, onChoose: () -> Unit) = Row(
    modifier = Modifier
        .fillMaxWidth()
        .selectable(selected = isChosen, role = Role.RadioButton, onClick = onChoose)
        .heightIn(min = 48.dp)
        .padding(horizontal = 16.dp),
    horizontalArrangement = Arrangement.spacedBy(12.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Box(Modifier.size(16.dp)) { if (isChosen) Glyph(Codicon.Check) }
    Text(label, modifier = Modifier.weight(1f), color = LaceTheme.colors["foreground"])
}
