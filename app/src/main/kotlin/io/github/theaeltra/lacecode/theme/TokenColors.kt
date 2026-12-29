package io.github.theaeltra.lacecode.theme

import androidx.compose.ui.graphics.Color

data class TokenStyle(
    val color: Color,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
)

/** Styles by TextMate scope, as in VS Code themes. */
class TokenColors(private val plain: TokenStyle, private val styles: Map<String, TokenStyle>) {
    /** The style of [scope] or of the closest scope that contains it. */
    operator fun get(scope: String): TokenStyle {
        var name = scope
        while (true) {
            styles[name]?.let { return it }
            if ('.' !in name) return plain
            name = name.substringBeforeLast('.')
        }
    }
}
