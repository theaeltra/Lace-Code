package io.github.theaeltra.lacecode.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertSame
import org.junit.Test

class TokenColorsTest {
    private val plain = TokenStyle(Color.White)
    private val keyword = TokenStyle(Color.Blue)
    private val control = TokenStyle(Color.Red)
    private val tokens = TokenColors(plain, mapOf("keyword" to keyword, "keyword.control" to control))

    @Test
    fun theClosestScopeWins() {
        assertSame(control, tokens["keyword.control.flow"])
        assertSame(keyword, tokens["keyword.operator"])
        assertSame(plain, tokens["keywords"])
        assertSame(plain, tokens["source"])
    }
}
