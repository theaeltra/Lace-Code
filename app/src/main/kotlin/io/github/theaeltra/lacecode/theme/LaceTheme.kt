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

private val LaceDark = WorkbenchColors(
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
    ),
)

private val LocalColors = staticCompositionLocalOf { LaceDark }

object LaceTheme {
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
