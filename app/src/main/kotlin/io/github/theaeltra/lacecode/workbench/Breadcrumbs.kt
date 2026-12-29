package io.github.theaeltra.lacecode.workbench

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.editor.SymbolKind
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostText
import io.github.theaeltra.lacecode.theme.LaceTheme

/** Back, forward, and where the cursor is: folders, the file, and the symbols around it. */
@Composable
internal fun Breadcrumbs(workbench: Workbench, project: Project) {
    val path = project.editors.active?.path ?: return
    val places = project.editors.places
    val symbols = workbench.caret.symbols
    val folders = remember(path, project.root) {
        generateSequence(path.parent) { it.parent }
            .takeWhile { it != project.root && it.isIn(project.root) }
            .toList()
            .asReversed()
    }
    val scroll = rememberScrollState()
    LaunchedEffect(path, symbols, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(32.dp)
            .background(LaceTheme.colors["breadcrumb.background"]),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconAction(Codicon.ArrowLeft, R.string.go_back, width = 40.dp, enabled = places.canGoBack) {
            workbench.goBack()
        }
        IconAction(Codicon.ArrowRight, R.string.go_forward, width = 40.dp, enabled = places.canGoForward) {
            workbench.goForward()
        }
        Row(
            modifier = Modifier.weight(1f).fillMaxHeight().horizontalScroll(scroll).padding(end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (folder in folders) {
                Part(HostText.display(folder.name), null, R.string.show_explorer) {
                    project.explorer.reveal(folder)
                    project.explorer.expand(folder)
                    workbench.showSideBar(SideView.Explorer)
                }
                Glyph(Codicon.ChevronRight, size = 12.dp)
            }
            Part(HostText.display(path.name), null, R.string.go_to_symbol, symbols.isEmpty(), path) {
                workbench.openQuick("@")
            }
            symbols.forEachIndexed { index, symbol ->
                Glyph(Codicon.ChevronRight, size = 12.dp)
                Part(symbol.name, symbolIcon(symbol.kind), R.string.go_to_symbol, index == symbols.lastIndex) {
                    workbench.openQuick("@")
                }
            }
        }
    }
}

@Composable
private fun Part(
    name: String,
    icon: Codicon?,
    @StringRes action: Int,
    isLast: Boolean = false,
    file: HostPath? = null,
    onClick: () -> Unit,
) {
    val color = LaceTheme.colors[if (isLast) "breadcrumb.focusForeground" else "breadcrumb.foreground"]
    Row(
        modifier = Modifier
            .fillMaxHeight()
            .clickable(role = Role.Button, onClickLabel = stringResource(action), onClick = onClick)
            .padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        icon?.let { Glyph(it, size = 14.dp) }
        file?.let { FileIcon(it.name, it.parent?.name) }
        Text(name, color = color, fontSize = 12.sp, maxLines = 1, softWrap = false)
    }
}

internal fun symbolIcon(kind: SymbolKind) = when (kind) {
    SymbolKind.Module -> Codicon.SymbolModule
    SymbolKind.Class -> Codicon.SymbolClass
    SymbolKind.Struct -> Codicon.SymbolStruct
    SymbolKind.Interface -> Codicon.SymbolInterface
    SymbolKind.Enum -> Codicon.SymbolEnum
    SymbolKind.EnumMember -> Codicon.SymbolEnumMember
    SymbolKind.Function, SymbolKind.Method -> Codicon.SymbolMethod
    SymbolKind.Field -> Codicon.SymbolField
    SymbolKind.Constant -> Codicon.SymbolConstant
    SymbolKind.Variable -> Codicon.SymbolVariable
    SymbolKind.Property -> Codicon.SymbolProperty
    SymbolKind.Heading -> Codicon.SymbolText
    SymbolKind.Tag -> Codicon.SymbolMisc
    SymbolKind.Rule -> Codicon.SymbolRuler
}
