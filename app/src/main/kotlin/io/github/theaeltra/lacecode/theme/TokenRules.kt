package io.github.theaeltra.lacecode.theme

import androidx.compose.ui.graphics.Color

/**
 * The TextMate scopes that VS Code would give to text of each style of the highlighter, best guess
 * first. A scope stands behind those that surround it. The first one that a rule of the theme names
 * is used. When a theme looks wrong, fix this table and not the theme.
 */
private val SCOPES = mapOf(
    "source" to listOf("source"),
    "comment" to listOf("source comment.line.double-slash", "source comment.block"),
    "string" to listOf("source string.quoted.double", "source string.quoted.single"),
    "constant.character.escape" to listOf("source string.quoted.double constant.character.escape"),
    "constant.numeric" to listOf("source constant.numeric.decimal", "source constant.numeric.integer"),
    "keyword" to listOf("source storage.type", "source keyword.other"),
    "keyword.control" to listOf("source keyword.control.flow"),
    "keyword.operator" to listOf("source keyword.operator"),
    "entity.name.function" to listOf(
        "source entity.name.function",
        "source support.function",
        "source meta.function-call",
    ),
    "entity.name.type" to listOf(
        "source entity.name.type.class",
        "source entity.name.class",
        "source support.class",
        "source support.type",
    ),
    "entity.name.tag" to listOf("text.html entity.name.tag"),
    "entity.name.label" to listOf("source entity.name.label"),
    "entity.other.attribute-name" to listOf("text.html entity.other.attribute-name"),
    "variable" to listOf("source variable.other.readwrite"),
    "variable.other.property" to listOf(
        "source variable.other.property",
        "source variable.other.object.property",
        "source support.type.property-name",
    ),
    "variable.other.constant" to listOf("source variable.other.constant", "source constant.other"),
    "punctuation" to listOf("source punctuation.separator", "source meta.brace"),
    "markup.heading" to listOf("text.html.markdown markup.heading heading.1 entity.name.section"),
    "markup.bold" to listOf("text.html.markdown markup.bold"),
    "markup.italic" to listOf("text.html.markdown markup.italic"),
    "markup.underline.link" to listOf("text.html.markdown markup.underline.link"),
    "markup.inline.raw" to listOf("text.html.markdown markup.inline.raw.string"),
    "invalid" to listOf("source invalid.illegal"),
)

/** The styles for code, with the rules of a theme applied as VS Code does. */
internal fun tokenColors(rules: List<TokenRule>, foreground: Color, hidden: Color): TokenColors {
    val matcher = RuleMatcher(rules)
    val plain = TokenStyle(foreground)
    val styles = SCOPES.mapValuesTo(HashMap()) { (name, stacks) ->
        val stack = (stacks.firstOrNull { matcher.names(it.split(' ')) } ?: stacks.first()).split(' ')
        val style = matcher.style(stack, foreground)
        when (name) {
            // Text between these marks would look like any other in a theme without a rule for them.
            "markup.bold" -> TokenStyle(style.color, bold = true, style.italic, style.underline)
            "markup.italic" -> TokenStyle(style.color, style.bold, italic = true, style.underline)
            else -> style
        }
    }
    styles["editorUnicodeHighlight"] = TokenStyle(hidden)
    return TokenColors(plain, styles)
}

/** Finds the rule for a scope: the longest name wins, then the closest surroundings, then the later rule. */
private class RuleMatcher(rules: List<TokenRule>) {
    private class Selector(val scope: String, val parents: List<String>, val rule: TokenRule) {
        val depth = scope.count { it == '.' }
    }

    /** The best comes first. */
    private val selectors = rules
        .flatMap { rule ->
            rule.scopes.mapNotNull { text ->
                val names = text.split(' ', '\t').filter { it.isNotEmpty() && it != ">" }
                // VS Code matches no rule with an exclusion here either.
                if (names.isEmpty() || names.any { it.startsWith("-") }) null
                else Selector(names.last(), names.dropLast(1).asReversed(), rule)
            }
        }
        .asReversed()
        .sortedWith { one, other ->
            compareValues(other.depth, one.depth).takeIf { it != 0 } ?: compareParents(other.parents, one.parents)
        }

    private fun compareParents(one: List<String>, other: List<String>): Int {
        for (index in 0 until minOf(one.size, other.size)) {
            val difference = one[index].length.compareTo(other[index].length)
            if (difference != 0) return difference
        }
        return one.size.compareTo(other.size)
    }

    /** Whether a rule gives a color to the innermost scope of [stack] itself. */
    fun names(stack: List<String>) = matching(stack, stack.lastIndex).any { it.foreground != null }

    fun style(stack: List<String>, foreground: Color): TokenStyle {
        var color = foreground
        var font = ""
        for (index in stack.indices) {
            val matching = matching(stack, index)
            matching.firstNotNullOfOrNull { it.foreground }?.let { color = it }
            matching.firstNotNullOfOrNull { it.fontStyle }?.let { font = it }
        }
        return TokenStyle(color, "bold" in font, "italic" in font, "underline" in font)
    }

    private fun matching(stack: List<String>, index: Int): Sequence<TokenRule> = selectors.asSequence()
        .filter { covers(it.scope, stack[index]) && surrounds(it.parents, stack, index) }
        .map { it.rule }

    private fun surrounds(parents: List<String>, stack: List<String>, index: Int): Boolean {
        var at = index - 1
        for (parent in parents) {
            while (at >= 0 && !covers(parent, stack[at])) at--
            if (at < 0) return false
            at--
        }
        return true
    }

    private fun covers(rule: String, scope: String) =
        scope.startsWith(rule) && (scope.length == rule.length || scope[rule.length] == '.')
}
