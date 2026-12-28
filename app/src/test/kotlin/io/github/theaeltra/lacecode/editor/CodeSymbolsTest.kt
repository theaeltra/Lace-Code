package io.github.theaeltra.lacecode.editor

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test

class CodeSymbolsTest {
    private fun symbol(name: String, depth: Int) = CodeSymbol(name, SymbolKind.Function, depth, 1, 1)

    private val symbols = listOf(
        symbol("Shape", 0),
        symbol("area", 1),
        symbol("inner", 2),
        symbol("setArea", 1),
        symbol("main", 0),
    )

    private fun names(query: String) = findSymbols(symbols, query).map { it.symbol.name }

    @Test
    fun readsWhatTheEditorLists() {
        val listed = JSONArray("""[{"name":"Two *b*","kind":12,"depth":1,"line":3,"column":4}]""")
        assertEquals(listOf(CodeSymbol("Two *b*", SymbolKind.Heading, 1, 3, 4)), codeSymbols(listed))
    }

    @Test
    fun findsTheSymbolsAround() {
        assertEquals(listOf("Shape", "area", "inner"), pathTo(symbols, 2).map { it.name })
        assertEquals(listOf("Shape", "setArea"), pathTo(symbols, 3).map { it.name })
        assertEquals(listOf("main"), pathTo(symbols, 4).map { it.name })
        assertEquals(emptyList<CodeSymbol>(), pathTo(symbols, -1))
        assertEquals(emptyList<CodeSymbol>(), pathTo(symbols, 5))
    }

    @Test
    fun listsAllInTheOrderOfTheTextWithoutAName() {
        assertEquals(symbols.map { it.name }, names(""))
    }

    @Test
    fun theBestMatchesComeFirst() {
        assertEquals(listOf("area", "setArea"), names("AREA"))
        assertEquals(listOf("Shape", "setArea"), names("sa"))
        assertEquals(listOf("inner", "main"), names("in"))
        assertEquals(emptyList<String>(), names("xyz"))
    }

    @Test
    fun knowsTheLettersAndTheSymbolAround() {
        val found = findSymbols(symbols, "s a").single { it.symbol.name == "setArea" }
        assertEquals(listOf(0, 3), found.matches)
        assertEquals("Shape", found.inside)
        assertEquals(null, findSymbols(symbols, "main").single().inside)
    }
}
