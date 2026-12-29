package io.github.theaeltra.lacecode.language

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RankingTest {
    @Test
    fun beginningsFitBestThenPartsThenLetters() {
        assertEquals(4, fit("get", "getName"))
        assertEquals(3, fit("Get", "getName"))
        assertEquals(2, fit("gN", "getName"))
        assertEquals(1, fit("ame", "getName"))
        assertEquals(0, fit("gm", "getName"))
        assertEquals(0, fit("", "getName"))
        assertNull(fit("xz", "getName"))
    }

    @Test
    fun equalFitsKeepTheOrderOfTheServer() {
        val items = listOf(
            Suggestion("format", order = "2"),
            Suggestion("other"),
            Suggestion("for", order = "3"),
            Suggestion("force", order = "1"),
            Suggestion("perform", order = "0"),
        )
        assertEquals(listOf("force", "format", "for", "perform"), ranked(items) { "for" }.map { it.label })
    }
}
