package io.github.theaeltra.lacecode.theme

import androidx.compose.ui.graphics.Color

/** Colors by VS Code color id. */
class WorkbenchColors(private val values: Map<String, Color>, val isLight: Boolean = false) {
    internal val ids get() = values.keys

    operator fun get(id: String): Color = values[id] ?: error("no color for $id")
}

/** A theme with every color that the app and the code need. */
internal class ColorTheme(
    /** Stays the same between versions, because the choice is stored by it. */
    val id: String,
    val label: String,
    val kind: ThemeKind,
    val colors: WorkbenchColors,
    val tokens: TokenColors,
)

internal fun colorTheme(id: String, label: String, kind: ThemeKind, data: ThemeData): ColorTheme {
    val colors = workbenchColors(kind, data.colors)
    val tokens = tokenColors(data.rules, colors["editor.foreground"], colors["editorUnicodeHighlight.border"])
    return ColorTheme(id, label, kind, colors, tokens)
}

/** A theme that comes with the app as a file. */
internal class BuiltInTheme(val id: String, val label: String, val kind: ThemeKind, private val file: String) {
    /** Reads files, so not for the main thread. [read] gets a path below the themes of the app. */
    fun load(read: (String) -> String) = colorTheme(id, label, kind, readTheme(file, read))
}

internal val BUILT_IN_THEMES = listOf(
    BuiltInTheme("lace-light", "Lace Light", ThemeKind.Light, "light_modern.json"),
    BuiltInTheme("high-contrast-dark", "High Contrast Dark", ThemeKind.HighContrastDark, "hc_black.json"),
    BuiltInTheme("high-contrast-light", "High Contrast Light", ThemeKind.HighContrastLight, "hc_light.json"),
)
