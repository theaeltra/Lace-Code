package io.github.theaeltra.lacecode.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Colors by VS Code color id. */
class WorkbenchColors(private val values: Map<String, Color>) {
    operator fun get(id: String): Color = values[id] ?: error("no color for $id")
}

internal val LaceDark = WorkbenchColors(
    mapOf(
        "editor.background" to Color(0xFF1F1F1F),
        "sideBar.background" to Color(0xFF181818),
        "sideBar.border" to Color(0xFF2B2B2B),
        "foreground" to Color(0xFFCCCCCC),
        "descriptionForeground" to Color(0xFF9D9D9D),
        "errorForeground" to Color(0xFFF85149),
        "focusBorder" to Color(0xFF0078D4),
        "button.background" to Color(0xFF0078D4),
        "button.foreground" to Color(0xFFFFFFFF),
        "button.secondaryBackground" to Color(0xFF313131),
        "button.secondaryForeground" to Color(0xFFCCCCCC),
        "testing.iconPassed" to Color(0xFF73C991),
        "editor.foreground" to Color(0xFFCCCCCC),
        "editor.lineHighlightBackground" to Color(0xFF282828),
        "editor.selectionBackground" to Color(0xFF264F78),
        "editorIndentGuide.background1" to Color(0xFF404040),
        "editor.findMatchBackground" to Color(0xFF9E6A03),
        "editor.findMatchHighlightBackground" to Color(0x55EA5C00),
        "editorBracketMatch.border" to Color(0xFF888888),
        "editorGutter.addedBackground" to Color(0xFF2EA043),
        "editorGutter.modifiedBackground" to Color(0xFF0078D4),
        "editorGutter.deletedBackground" to Color(0xFFF85149),
        "editorGutter.foldingControlForeground" to Color(0xFFC5C5C5),
        "editorCursor.foreground" to Color(0xFFAEAFAD),
        "editorLineNumber.foreground" to Color(0xFF6E7681),
        "editorLineNumber.activeForeground" to Color(0xFFCCCCCC),
        "scrollbarSlider.background" to Color(0x66797979),
        "activityBar.background" to Color(0xFF181818),
        "activityBar.foreground" to Color(0xFFD7D7D7),
        "activityBar.inactiveForeground" to Color(0xFF868686),
        "activityBar.border" to Color(0xFF2B2B2B),
        "titleBar.activeBackground" to Color(0xFF181818),
        "titleBar.activeForeground" to Color(0xFFCCCCCC),
        "tab.activeBackground" to Color(0xFF1F1F1F),
        "tab.inactiveBackground" to Color(0xFF181818),
        "tab.activeForeground" to Color(0xFFFFFFFF),
        "tab.inactiveForeground" to Color(0xFF9D9D9D),
        "tab.border" to Color(0xFF2B2B2B),
        "tab.activeBorderTop" to Color(0xFF0078D4),
        "diffEditor.insertedLineBackground" to Color(0x339BB955),
        "diffEditor.removedLineBackground" to Color(0x33FF0000),
        "diffEditor.insertedTextBackground" to Color(0x339CCC2C),
        "diffEditor.removedTextBackground" to Color(0x33FF0000),
        "diffEditor.unchangedRegionBackground" to Color(0xFF181818),
        "gitDecoration.addedResourceForeground" to Color(0xFF81B88B),
        "gitDecoration.deletedResourceForeground" to Color(0xFFC74E39),
        "gitDecoration.modifiedResourceForeground" to Color(0xFFE2C08D),
        "gitDecoration.untrackedResourceForeground" to Color(0xFF73C991),
        "gitDecoration.renamedResourceForeground" to Color(0xFF73C991),
        "gitDecoration.conflictingResourceForeground" to Color(0xFFE4676B),
        "activityBarBadge.background" to Color(0xFF0078D4),
        "activityBarBadge.foreground" to Color(0xFFFFFFFF),
        "inputValidation.errorBackground" to Color(0xFF5A1D1D),
        "breadcrumb.background" to Color(0xFF1F1F1F),
        "breadcrumb.foreground" to Color(0xFF9D9D9D),
        "breadcrumb.focusForeground" to Color(0xFFE0E0E0),
        "statusBar.background" to Color(0xFF181818),
        "statusBar.foreground" to Color(0xFFCCCCCC),
        "statusBar.border" to Color(0xFF2B2B2B),
        "list.activeSelectionBackground" to Color(0xFF04395E),
        "list.activeSelectionForeground" to Color(0xFFFFFFFF),
        "list.inactiveSelectionBackground" to Color(0xFF37373D),
        "list.dropBackground" to Color(0xFF062F4A),
        "input.background" to Color(0xFF313131),
        "input.foreground" to Color(0xFFCCCCCC),
        "input.border" to Color(0xFF3C3C3C),
        "inputOption.activeBackground" to Color(0x822489DB),
        "menu.background" to Color(0xFF1F1F1F),
        "notifications.background" to Color(0xFF1F1F1F),
        "notifications.border" to Color(0xFF2B2B2B),
        "editorWidget.background" to Color(0xFF202020),
        "inputValidation.warningBackground" to Color(0xFF352A05),
        "editorWarning.foreground" to Color(0xFFCCA700),
        "icon.foreground" to Color(0xFFCCCCCC),
        "sideBarTitle.foreground" to Color(0xFFCCCCCC),
        "textLink.foreground" to Color(0xFF4DAAFC),
        "panel.background" to Color(0xFF181818),
        "panel.border" to Color(0xFF2B2B2B),
        "terminal.background" to Color(0xFF181818),
        "terminal.foreground" to Color(0xFFCCCCCC),
        "terminal.selectionBackground" to Color(0xFF264F78),
        "terminalCursor.foreground" to Color(0xFFAEAFAD),
        "terminal.ansiBlack" to Color(0xFF000000),
        "terminal.ansiRed" to Color(0xFFCD3131),
        "terminal.ansiGreen" to Color(0xFF0DBC79),
        "terminal.ansiYellow" to Color(0xFFE5E510),
        "terminal.ansiBlue" to Color(0xFF2472C8),
        "terminal.ansiMagenta" to Color(0xFFBC3FBC),
        "terminal.ansiCyan" to Color(0xFF11A8CD),
        "terminal.ansiWhite" to Color(0xFFE5E5E5),
        "terminal.ansiBrightBlack" to Color(0xFF666666),
        "terminal.ansiBrightRed" to Color(0xFFF14C4C),
        "terminal.ansiBrightGreen" to Color(0xFF23D18B),
        "terminal.ansiBrightYellow" to Color(0xFFF5F543),
        "terminal.ansiBrightBlue" to Color(0xFF3B8EEA),
        "terminal.ansiBrightMagenta" to Color(0xFFD670D6),
        "terminal.ansiBrightCyan" to Color(0xFF29B8DB),
        "terminal.ansiBrightWhite" to Color(0xFFE5E5E5),
    ),
)

private val LaceDarkTokens = TokenColors(
    plain = TokenStyle(Color(0xFFCCCCCC)),
    styles = mapOf(
        "comment" to TokenStyle(Color(0xFF6A9955)),
        "string" to TokenStyle(Color(0xFFCE9178)),
        "constant.character.escape" to TokenStyle(Color(0xFFD7BA7D)),
        "constant.numeric" to TokenStyle(Color(0xFFB5CEA8)),
        "keyword" to TokenStyle(Color(0xFF569CD6)),
        "keyword.control" to TokenStyle(Color(0xFFC586C0)),
        "keyword.operator" to TokenStyle(Color(0xFFD4D4D4)),
        "entity.name.function" to TokenStyle(Color(0xFFDCDCAA)),
        "entity.name.type" to TokenStyle(Color(0xFF4EC9B0)),
        "entity.name.tag" to TokenStyle(Color(0xFF569CD6)),
        "entity.name.label" to TokenStyle(Color(0xFFC8C8C8)),
        "entity.other.attribute-name" to TokenStyle(Color(0xFF9CDCFE)),
        "variable" to TokenStyle(Color(0xFF9CDCFE)),
        "variable.other.constant" to TokenStyle(Color(0xFF4FC1FF)),
        "markup.heading" to TokenStyle(Color(0xFF569CD6), bold = true),
        "markup.bold" to TokenStyle(Color(0xFF569CD6), bold = true),
        "markup.italic" to TokenStyle(Color(0xFFCCCCCC), italic = true),
        "markup.underline.link" to TokenStyle(Color(0xFFCE9178), underline = true),
        "markup.inline.raw" to TokenStyle(Color(0xFFCE9178)),
        "invalid" to TokenStyle(Color(0xFFF44747)),
        "editorUnicodeHighlight" to TokenStyle(Color(0xFFBD9B03)),
    ),
)

private val LocalColors = staticCompositionLocalOf { LaceDark }
private val LocalTokens = staticCompositionLocalOf { LaceDarkTokens }

object LaceTheme {
    val tokens: TokenColors
        @Composable
        @ReadOnlyComposable
        get() = LocalTokens.current

    val colors: WorkbenchColors
        @Composable
        @ReadOnlyComposable
        get() = LocalColors.current
}

@Composable
fun LaceTheme(content: @Composable () -> Unit) {
    val colors = LaceDark
    CompositionLocalProvider(LocalColors provides colors) {
        MaterialTheme(
            colorScheme = darkColorScheme(
                primary = colors["button.background"],
                onPrimary = colors["button.foreground"],
                secondaryContainer = colors["button.secondaryBackground"],
                onSecondaryContainer = colors["button.secondaryForeground"],
                background = colors["editor.background"],
                onBackground = colors["foreground"],
                surface = colors["editor.background"],
                onSurface = colors["foreground"],
                onSurfaceVariant = colors["descriptionForeground"],
                outline = colors["sideBar.border"],
                error = colors["errorForeground"],
                surfaceContainerLowest = colors["menu.background"],
                surfaceContainerLow = colors["menu.background"],
                surfaceContainer = colors["menu.background"],
                surfaceContainerHigh = colors["editorWidget.background"],
                surfaceContainerHighest = colors["editorWidget.background"],
            ),
            shapes = Shapes(small = RoundedCornerShape(4.dp), medium = RoundedCornerShape(8.dp)),
            typography = Typography(
                bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
                labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
            ),
            content = content,
        )
    }
}
