package io.github.theaeltra.lacecode.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/** Between two cards, and between a card and the edge of the window. */
internal val GAP = 4.dp

private val DARK_TINTS = listOf(0.18f, 0.04f, 0.10f)
private val LIGHT_TINTS = listOf(0.14f, 0.03f, 0.10f)
private const val TINT_STEP = 0.01f
private const val READABLE_CONTRAST = 4.5f

/** More than this in one channel, and a part of the window has a color of its own. */
private const val SAME_COLOR = 0.05f

/** The edge of a card is there to be felt, not to be looked at. */
private const val EDGE_CONTRAST = 1.5f
private const val EDGE_STEP = 0.05f

/**
 * The colors behind the cards, from the top left to the bottom right: [base] with a little of [accent].
 *
 * A color gets less of the accent when one of the [texts] could not be read on it.
 */
internal fun backdropColors(base: Color, accent: Color, texts: List<Color>, isLight: Boolean): List<Color> {
    val needed = texts.map { it to minOf(READABLE_CONTRAST, contrast(it, base)) }
    return (if (isLight) LIGHT_TINTS else DARK_TINTS).map { tint ->
        generateSequence(tint) { it - TINT_STEP }
            .takeWhile { it > 0 }
            .map { accent.copy(alpha = it).compositeOver(base) }
            .firstOrNull { color -> needed.all { (text, least) -> contrast(text, color) >= least } }
            ?: base
    }
}

/** [border] on [surface], weak enough for the edge of a card. Some themes draw all their borders in the accent color. */
internal fun quietEdge(border: Color, surface: Color): Color =
    generateSequence(border.alpha) { it - EDGE_STEP }
        .takeWhile { it > EDGE_STEP }
        .map { border.copy(alpha = it) }
        .firstOrNull { contrast(it.compositeOver(surface), surface) <= EDGE_CONTRAST }
        ?: border.copy(alpha = minOf(border.alpha, EDGE_STEP))

/** High-contrast themes show the edges of things with lines, so they get no gradients. */
internal val WorkbenchColors.hasOutlines get() = this["contrastBorder"].alpha > 0

/** Whether the part with the background [id] belongs to the frame, or has a color of its own, such as a blue status bar. */
internal fun WorkbenchColors.isFrame(id: String): Boolean {
    val one = this[id]
    val frame = this["titleBar.activeBackground"]
    return maxOf(abs(one.red - frame.red), abs(one.green - frame.green), abs(one.blue - frame.blue)) <= SAME_COLOR
}

/** The colors behind the whole workbench, where the title bar and mostly the status bar have their text. */
internal fun WorkbenchColors.frameColors(accent: Color): List<Color> {
    val base = this["titleBar.activeBackground"]
    if (hasOutlines) return listOf(base, base)
    val texts = listOf("titleBar.activeForeground") + listOf("statusBar.foreground").filter { isFrame("statusBar.background") }
    return backdropColors(base, accent, texts.map(::get), isLight)
}

/** What the cards of the workbench lie on. */
@Composable
internal fun frameBrush(): Brush {
    val colors = LaceTheme.colors
    val accent = MaterialTheme.colorScheme.primary
    return remember(colors, accent) { Brush.linearGradient(colors.frameColors(accent)) }
}

/** The same for a screen with text directly on the color of the editor. */
@Composable
internal fun screenBrush(): Brush {
    val colors = LaceTheme.colors
    val accent = MaterialTheme.colorScheme.primary
    return remember(colors, accent) {
        val base = colors["editor.background"]
        val texts = listOf("foreground", "descriptionForeground", "textLink.foreground").map(colors::get)
        val shades = if (colors.hasOutlines) listOf(base, base) else backdropColors(base, accent, texts, colors.isLight)
        Brush.linearGradient(shades)
    }
}

/** The background of a bar in the frame. Transparent where the frame shows through. */
@Composable
@ReadOnlyComposable
internal fun barColor(id: String): Color {
    val colors = LaceTheme.colors
    return if (colors.isFrame(id)) Color.Transparent else colors[id]
}

/** The edge of a card or a menu with the background [id]. */
@Composable
internal fun cardBorder(id: String): Color {
    val colors = LaceTheme.colors
    return remember(colors, id) {
        val border = colors["sideBar.border"].takeIf { it.alpha > 0 } ?: colors["panel.border"]
        if (colors.hasOutlines) border else quietEdge(border, colors[id])
    }
}

/** A part of the workbench on the frame, with rounded corners and a thin edge. */
@Composable
internal fun Modifier.card(background: String): Modifier {
    val shape = MaterialTheme.shapes.medium
    return clip(shape).background(LaceTheme.colors[background]).border(1.dp, cardBorder(background), shape)
}

/** Behind the name of the file in the title bar. Lighter than the frame, whether that is light or dark. */
@Composable
@ReadOnlyComposable
internal fun titleFieldColor(): Color {
    val isBright = LaceTheme.colors["titleBar.activeBackground"].luminance() > 0.5f
    return Color.White.copy(alpha = if (isBright) 0.6f else 0.07f)
}
