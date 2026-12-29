package io.github.theaeltra.lacecode.language

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnWordsTest {
    private fun words(text: String, except: String = "") = wordsOf(text, except).map { it.label }

    @Test
    fun wordsAreFoundOnce() {
        assertEquals(listOf("total", "price", "tax_2", "über"), words("total = price + tax_2 * 1234 + total; a b2 über"))
    }

    @Test
    fun theWordBeingTypedIsNotItsOwnSuggestion() {
        assertEquals(listOf("total"), words("total tot", except = "tot"))
        assertEquals(listOf("tot", "total"), words("tot total tot", except = "tot"))
    }

    @Test
    fun relatedLanguagesShareTheirKeywords() {
        fun has(language: String, word: String) = keywordsOf(language).any { it.label == word }
        assertTrue(has("typescriptreact", "return") || has("typescript", "return"))
        assertTrue(has("typescriptreact", "interface"))
        assertTrue(has("typescriptreact", "const"))
        assertTrue(has("cpp", "while"))
        assertTrue(has("scss", "flex"))
        assertEquals(emptyList<Suggestion>(), keywordsOf("plaintext"))
    }
}
