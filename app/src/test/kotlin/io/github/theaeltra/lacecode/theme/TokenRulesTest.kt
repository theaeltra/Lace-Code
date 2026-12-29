package io.github.theaeltra.lacecode.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test

class TokenRulesTest {
    private fun rule(scope: String, foreground: Color?, font: String? = null) =
        TokenRule(scope.split(',').filter { it.isNotEmpty() }, foreground, font)

    private fun colors(vararg rules: TokenRule) = tokenColors(rules.toList(), Color.White, Color.Gray)

    @Test
    fun theLongestScopeWinsAndThenTheLaterRule() {
        val tokens = colors(
            rule("keyword.control", Color.Red),
            rule("keyword", Color.Blue),
            rule("comment", Color.Red),
            rule("comment", Color.Green),
        )
        assertEquals(Color.Red, tokens["keyword.control"].color)
        assertEquals(Color.Blue, tokens["keyword"].color)
        assertEquals(Color.Green, tokens["comment"].color)
        assertEquals(Color.White, tokens["string"].color)
    }

    @Test
    fun surroundingScopesCount() {
        val tokens = colors(
            rule("source string", Color.Red),
            rule("string", Color.Blue),
            rule("text.html comment", Color.Red),
        )
        assertEquals(Color.Red, tokens["string"].color)
        assertEquals("a rule for another language", Color.White, tokens["comment"].color)
    }

    @Test
    fun colorAndFontComeFromDifferentRules() {
        val tokens = colors(
            rule("comment", Color.Red),
            rule("comment.line", null, "italic"),
            rule("entity.name.function", Color.Blue, "bold underline"),
        )
        assertEquals(TokenStyle(Color.Red, italic = true), tokens["comment"])
        assertEquals(TokenStyle(Color.Blue, bold = true, underline = true), tokens["entity.name.function"])
    }

    @Test
    fun aThemeMayNameOnlyRelatedScopes() {
        val tokens = colors(rule("support.function", Color.Red), rule("support.type", Color.Blue))
        assertEquals(Color.Red, tokens["entity.name.function"].color)
        assertEquals(Color.Blue, tokens["entity.name.type"].color)
    }

    @Test
    fun anExcludedScopeAndEmphasisAreHandled() {
        val tokens = colors(rule("comment - string", Color.Red))
        assertEquals(Color.White, tokens["comment"].color)
        assertEquals(true, tokens["markup.bold"].bold)
        assertEquals(true, tokens["markup.italic"].italic)
        assertEquals(Color.Gray, tokens["editorUnicodeHighlight"].color)
    }
}
