package io.github.theaeltra.lacecode.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance

/**
 * The colors that VS Code uses where a theme gives none, for dark, light, and both high-contrast kinds.
 *
 * A value is a color, `-` for none, or another id. `*0.7` changes its opacity, `+0.3` and `-0.3` its lightness.
 */
private const val DEFAULTS = """
contrastBorder: - | - | #6FC3DF | #0F4A85
contrastActiveBorder: - | - | focusBorder | focusBorder
foreground: #CCCCCC | #616161 | #FFFFFF | #292929
descriptionForeground: foreground*0.7 | #717171 | foreground*0.7 | foreground*0.7
errorForeground: #F48771 | #A1260D | #F48771 | #B5200D
focusBorder: #007FD4 | #0090F1 | #F38518 | #006BBD
icon.foreground: #C5C5C5 | #424242 | #FFFFFF | #292929
textLink.foreground: #3794FF | #006AB1 | #21A6FF | #0F4A85
button.background: #0E639C | #007ACC | #000000 | #0F4A85
button.foreground: #FFFFFF
button.secondaryBackground: list.hoverBackground | list.hoverBackground | - | #FFFFFF
button.secondaryForeground: foreground | foreground | #FFFFFF | foreground
testing.iconPassed: #73C991 | #007100 | #73C991 | #007100
editor.background: #1E1E1E | #FFFFFF | #000000 | #FFFFFF
editor.foreground: #BBBBBB | #333333 | #FFFFFF | foreground
editor.lineHighlightBackground: -
editor.selectionBackground: #264F78 | #ADD6FF | #F3F518 | #0F4A85
editorWhitespace.foreground: #E3E4E229 | #33333333 | #E3E4E229 | #CCCCCC
editorIndentGuide.background: editorWhitespace.foreground
editorIndentGuide.background1: editorIndentGuide.background
editor.findMatchBackground: #515C6A | #A8AC94 | contrastActiveBorder*0.6 | contrastActiveBorder*0.6
editor.findMatchHighlightBackground: #EA5C0055 | #EA5C0055 | contrastActiveBorder*0.35 | contrastActiveBorder*0.35
editorBracketMatch.border: #888888 | #B9B9B9 | contrastBorder | contrastBorder
editorGutter.addedBackground: #487E02 | #48985D | #487E02 | #48985D
editorGutter.modifiedBackground: #1B81A8 | #2090D3 | #1B81A8 | #2090D3
editorGutter.deletedBackground: editorError.foreground
editorGutter.foldingControlForeground: icon.foreground
editorError.foreground: #F14C4C | #E51400 | #F48771 | #B5200D
editorWarning.foreground: #CCA700 | #BF8803 | #FFD370 | #895503
editorInfo.foreground: #3794FF | #1A85FF | #3794FF | #1A85FF
editorUnicodeHighlight.border: #BD9B03 | #CEA33D | #BD9B03 | #CEA33D
editorCursor.foreground: #AEAFAD | #000000 | #FFFFFF | #0F4A85
editorLineNumber.foreground: #858585 | #237893 | #FFFFFF | #292929
editorActiveLineNumber.foreground: #C6C6C6 | #0B216F | contrastActiveBorder | contrastActiveBorder
editorLineNumber.activeForeground: editorActiveLineNumber.foreground
scrollbarSlider.background: #79797966 | #64646466 | contrastBorder*0.6 | contrastBorder*0.4
sideBar.background: #252526 | #F3F3F3 | #000000 | #FFFFFF
sideBar.foreground: foreground
sideBar.border: - | - | contrastBorder | contrastBorder
sideBarTitle.foreground: sideBar.foreground
activityBar.background: #333333 | #2C2C2C | #000000 | #FFFFFF
activityBar.foreground: #FFFFFF | #FFFFFF | #FFFFFF | editor.foreground
activityBar.inactiveForeground: activityBar.foreground*0.4 | activityBar.foreground*0.4 | #FFFFFF | editor.foreground
activityBar.border: - | - | contrastBorder | contrastBorder
activityBarBadge.background: #007ACC | #007ACC | #000000 | #0F4A85
activityBarBadge.foreground: #FFFFFF
titleBar.activeBackground: #3C3C3C | #DDDDDD | #000000 | #FFFFFF
titleBar.activeForeground: #CCCCCC | #333333 | #FFFFFF | #292929
tab.activeBackground: editor.background
tab.inactiveBackground: #2D2D2D | #ECECEC | - | -
tab.activeForeground: #FFFFFF | #333333 | #FFFFFF | #292929
tab.inactiveForeground: tab.activeForeground*0.5 | tab.activeForeground*0.7 | #FFFFFF | #292929
tab.border: #252526 | #F3F3F3 | contrastBorder | contrastBorder
tab.activeBorderTop: - | - | - | #B5200D
diffEditor.insertedLineBackground: #9BB95533 | #9BB95533 | - | -
diffEditor.removedLineBackground: #FF000033 | #FF000033 | - | -
diffEditor.insertedTextBackground: #9CCC2C33 | #9CCC2C40 | - | -
diffEditor.removedTextBackground: #FF000033 | #FF000033 | - | -
diffEditor.unchangedRegionBackground: sideBar.background
gitDecoration.addedResourceForeground: #81B88B | #587C0C | #A1E3AD | #374E06
gitDecoration.modifiedResourceForeground: #E2C08D | #895503 | #E2C08D | #895503
gitDecoration.deletedResourceForeground: #C74E39 | #AD0707 | #C74E39 | #AD0707
gitDecoration.renamedResourceForeground: #73C991 | #007100 | #73C991 | #007100
gitDecoration.untrackedResourceForeground: #73C991 | #007100 | #73C991 | #007100
gitDecoration.conflictingResourceForeground: #E4676B | #AD0707 | #C74E39 | #AD0707
inputValidation.errorBackground: #5A1D1D | #F2DEDE | #000000 | #FFFFFF
inputValidation.warningBackground: #352A05 | #F6F5D2 | #000000 | #FFFFFF
breadcrumb.background: editor.background
breadcrumb.foreground: foreground*0.8
breadcrumb.focusForeground: foreground+0.1 | foreground-0.2 | foreground+0.1 | foreground+0.1
statusBar.background: #007ACC | #007ACC | - | -
statusBar.foreground: #FFFFFF | #FFFFFF | #FFFFFF | editor.foreground
statusBar.border: - | - | contrastBorder | contrastBorder
list.hoverBackground: #2A2D2E | #F0F0F0 | #FFFFFF1A | #0F4A851A
list.activeSelectionBackground: #04395E | #0060C0 | focusBorder*0.35 | focusBorder*0.2
list.activeSelectionForeground: #FFFFFF | #FFFFFF | foreground | foreground
list.inactiveSelectionBackground: #37373D | #E4E6F1 | focusBorder*0.35 | focusBorder*0.2
list.dropBackground: #062F4A | #D6EBFF | list.hoverBackground | list.hoverBackground
input.background: #3C3C3C | #FFFFFF | #000000 | #FFFFFF
input.foreground: foreground
input.border: - | - | contrastBorder | contrastBorder
inputOption.activeBackground: focusBorder*0.4 | focusBorder*0.2 | focusBorder*0.35 | focusBorder*0.2
dropdown.background: #3C3C3C | #FFFFFF | #000000 | #FFFFFF
menu.background: dropdown.background
editorWidget.background: #252526 | #F3F3F3 | #0C141F | #FFFFFF
notifications.background: editorWidget.background
notificationCenterHeader.background: notifications.background+0.3 | notifications.background-0.05 | notifications.background | notifications.background
notifications.border: notificationCenterHeader.background | notificationCenterHeader.background | contrastBorder | contrastBorder
panel.background: editor.background
panel.border: #80808059 | #80808059 | contrastBorder | contrastBorder
terminal.background: panel.background
terminal.foreground: #CCCCCC | #333333 | #FFFFFF | #292929
terminal.selectionBackground: editor.selectionBackground
terminalCursor.foreground: terminal.foreground
terminal.ansiBlack: #000000 | #000000 | #000000 | #292929
terminal.ansiRed: #CD3131 | #CD3131 | #CD0000 | #CD3131
terminal.ansiGreen: #0DBC79 | #107C10 | #00CD00 | #136C13
terminal.ansiYellow: #E5E510 | #949800 | #CDCD00 | #949800
terminal.ansiBlue: #2472C8 | #0451A5 | #0000EE | #0451A5
terminal.ansiMagenta: #BC3FBC | #BC05BC | #CD00CD | #BC05BC
terminal.ansiCyan: #11A8CD | #0598BC | #00CDCD | #0598BC
terminal.ansiWhite: #E5E5E5 | #555555 | #E5E5E5 | #555555
terminal.ansiBrightBlack: #666666 | #666666 | #7F7F7F | #666666
terminal.ansiBrightRed: #F14C4C | #F14C4C | #FF0000 | #CD3131
terminal.ansiBrightGreen: #23D18B | #14CE14 | #00FF00 | #00BC00
terminal.ansiBrightYellow: #F5F543 | #B5BA00 | #FFFF00 | #B5BA00
terminal.ansiBrightBlue: #3B8EEA | #3B8EEA | #5C5CFF | #0451A5
terminal.ansiBrightMagenta: #D670D6 | #D670D6 | #FF00FF | #BC05BC
terminal.ansiBrightCyan: #29B8DB | #29B8DB | #00FFFF | #0598BC
terminal.ansiBrightWhite: #E5E5E5 | #A5A5A5 | #FFFFFF | #A5A5A5
"""

private val Defaults: Map<String, List<String>> by lazy {
    DEFAULTS.trim().lines().associate { line ->
        val (id, values) = line.split(": ", limit = 2)
        val each = values.split(" | ")
        id to List(ThemeKind.entries.size) { each.getOrElse(it) { each.first() } }
    }
}

/** Drawn as whole areas, so nothing may shine through. From the back to the front. */
private val SURFACES = listOf(
    "sideBar.background",
    "activityBar.background",
    "titleBar.activeBackground",
    "statusBar.background",
    "panel.background",
    "terminal.background",
    "breadcrumb.background",
    "tab.activeBackground",
    "tab.inactiveBackground",
    "menu.background",
    "editorWidget.background",
    "notifications.background",
    "input.background",
    "inputValidation.errorBackground",
    "inputValidation.warningBackground",
    "diffEditor.unchangedRegionBackground",
    "button.background",
    "button.secondaryBackground",
    "activityBarBadge.background",
)

/** Text of the app's own controls, with what it is drawn on. */
private val READABLE = listOf(
    "foreground" to "sideBar.background",
    "descriptionForeground" to "sideBar.background",
    "errorForeground" to "sideBar.background",
    "textLink.foreground" to "sideBar.background",
    "sideBarTitle.foreground" to "sideBar.background",
    "titleBar.activeForeground" to "titleBar.activeBackground",
    "tab.activeForeground" to "tab.activeBackground",
    "tab.inactiveForeground" to "tab.inactiveBackground",
    "statusBar.foreground" to "statusBar.background",
    "breadcrumb.foreground" to "breadcrumb.background",
    "breadcrumb.focusForeground" to "breadcrumb.background",
    "input.foreground" to "input.background",
    "button.foreground" to "button.background",
    "button.secondaryForeground" to "button.secondaryBackground",
    "activityBarBadge.foreground" to "activityBarBadge.background",
    "list.activeSelectionForeground" to "list.activeSelectionBackground",
)

private const val TEXT_CONTRAST = 4.5f
private const val LOW_CONTRAST = 3f

/** All colors of the app for a theme that gives the colors in [given]. */
internal fun workbenchColors(kind: ThemeKind, given: Map<String, Color>): WorkbenchColors {
    val values = Resolver(kind, given).all()
    val back = values.getValue("editor.background").compositeOver(if (kind.isLight) Color.White else Color.Black)
    values["editor.background"] = back
    for (id in SURFACES) values[id] = values.getValue(id).compositeOver(back)

    val sideBar = values.getValue("sideBar.background")
    val defaults by lazy { Resolver(kind, emptyMap()).all() }
    for ((text, surface) in READABLE) {
        val behind = values.getValue(surface).compositeOver(sideBar)
        values[text] = readable(values.getValue(text), defaults.getValue(text), behind)
    }

    // The same text is drawn on all of these, so one that does not suit it takes the color of the side bar.
    val foreground = values.getValue("foreground")
    for (id in listOf("menu.background", "editorWidget.background", "notifications.background")) {
        if (contrast(foreground, values.getValue(id)) < LOW_CONTRAST && contrast(foreground, sideBar) >= LOW_CONTRAST) {
            values[id] = sideBar
        }
    }

    // VS Code gives selected text its own color in some themes. The app keeps the colors of the code instead.
    for ((selection, text, surface) in SELECTIONS) {
        val behind = values.getValue(surface)
        val color = values.getValue(selection)
        if (contrast(values.getValue(text), color.compositeOver(behind)) < LOW_CONTRAST) {
            values[selection] = values.getValue("focusBorder").copy(alpha = 0.4f)
        }
    }
    return WorkbenchColors(values, kind.isLight)
}

private val SELECTIONS = listOf(
    Triple("editor.selectionBackground", "editor.foreground", "editor.background"),
    Triple("terminal.selectionBackground", "terminal.foreground", "terminal.background"),
)

private fun readable(color: Color, default: Color, behind: Color): Color {
    val own = contrast(color, behind)
    if (own >= TEXT_CONTRAST) return color
    val other = contrast(default, behind)
    return when {
        other >= TEXT_CONTRAST -> default
        maxOf(own, other) >= LOW_CONTRAST -> if (own >= other) color else default
        contrast(Color.White, behind) >= contrast(Color.Black, behind) -> Color.White
        else -> Color.Black
    }
}

/** From 1 to 21, as WCAG measures it. [behind] must be opaque. */
internal fun contrast(text: Color, behind: Color): Float {
    val one = text.compositeOver(behind).luminance()
    val other = behind.luminance()
    return (maxOf(one, other) + 0.05f) / (minOf(one, other) + 0.05f)
}

private class Resolver(private val kind: ThemeKind, private val given: Map<String, Color>) {
    private val found = HashMap<String, Color>()

    fun all(): MutableMap<String, Color> = Defaults.keys.associateWithTo(HashMap(), ::color)

    private fun color(id: String): Color = found.getOrPut(id) {
        given[id] ?: evaluate(Defaults.getValue(id)[kind.ordinal])
    }

    private fun evaluate(value: String): Color {
        if (value == "-") return Color.Transparent
        if (value.startsWith("#")) return parseColor(value) ?: error("not a color: $value")
        val sign = value.indexOfAny(charArrayOf('*', '+', '-'))
        if (sign < 0) return color(value)
        val base = color(value.substring(0, sign))
        val amount = value.substring(sign + 1).toFloat()
        return when (value[sign]) {
            '*' -> base.copy(alpha = base.alpha * amount)
            '+' -> base.scaled(1 + amount)
            else -> base.scaled(1 - amount)
        }
    }

    private fun Color.scaled(factor: Float) = Color(
        red = (red * factor).coerceIn(0f, 1f),
        green = (green * factor).coerceIn(0f, 1f),
        blue = (blue * factor).coerceIn(0f, 1f),
        alpha = alpha,
    )
}
