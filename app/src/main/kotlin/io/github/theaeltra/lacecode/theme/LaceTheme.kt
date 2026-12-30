package io.github.theaeltra.lacecode.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val LocalColors = staticCompositionLocalOf { LaceDark.colors }
private val LocalTokens = staticCompositionLocalOf { LaceDark.tokens }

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
internal fun LaceTheme(theme: ColorTheme, content: @Composable () -> Unit) {
    val colors = theme.colors
    CompositionLocalProvider(LocalColors provides colors, LocalTokens provides theme.tokens) {
        // Buttons of high-contrast themes are black on black. Switches and text cursors must still be seen.
        val button = colors["button.background"]
        val isSeen = contrast(button, colors["editor.background"]) >= 1.5f
        val accent = if (isSeen) button else colors["focusBorder"]
        val onAccent = if (isSeen) colors["button.foreground"] else colors["editor.background"]
        MaterialTheme(
            colorScheme = (if (colors.isLight) lightColorScheme() else darkColorScheme()).copy(
                primary = accent,
                onPrimary = onAccent,
                secondaryContainer = colors["button.secondaryBackground"],
                onSecondaryContainer = colors["button.secondaryForeground"],
                background = colors["editor.background"],
                onBackground = colors["foreground"],
                surface = colors["editor.background"],
                onSurface = colors["foreground"],
                onSurfaceVariant = colors["descriptionForeground"],
                outline = colors["sideBar.border"].takeIf { it.alpha > 0 } ?: colors["descriptionForeground"],
                error = colors["errorForeground"],
                surfaceContainerLowest = colors["menu.background"],
                surfaceContainerLow = colors["menu.background"],
                surfaceContainer = colors["menu.background"],
                surfaceContainerHigh = colors["editorWidget.background"],
                surfaceContainerHighest = colors["editorWidget.background"],
            ),
            shapes = Shapes(
                extraSmall = RoundedCornerShape(8.dp),
                small = RoundedCornerShape(8.dp),
                medium = RoundedCornerShape(12.dp),
                large = RoundedCornerShape(16.dp),
                extraLarge = RoundedCornerShape(20.dp),
            ),
            typography = Typography(
                bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
                labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
            ),
            content = content,
        )
    }
}
