package io.github.theaeltra.lacecode.editor

import org.json.JSONArray

/** The order matches `SymbolKind` in `crates/lace-editor/src/highlight/symbols.rs`. */
internal enum class SymbolKind {
    Module, Class, Struct, Interface, Enum, EnumMember, Function, Method, Field, Constant, Variable, Property,
    Heading, Tag, Rule,
}

/** A definition in a text. [line] and [column] are those of its name, from 1. */
internal data class CodeSymbol(
    val name: String,
    val kind: SymbolKind,
    /** How many other symbols it is in. */
    val depth: Int,
    val line: Int,
    val column: Int,
)

/** The symbols in the order of the text. [current] is the innermost one around the cursor, or -1. */
internal class Outline(val symbols: List<CodeSymbol>, val current: Int)

internal fun codeSymbols(symbols: JSONArray): List<CodeSymbol> = List(symbols.length()) {
    val symbol = symbols.getJSONObject(it)
    CodeSymbol(
        name = symbol.getString("name"),
        kind = SymbolKind.entries[symbol.getInt("kind")],
        depth = symbol.getInt("depth"),
        line = symbol.getInt("line"),
        column = symbol.getInt("column"),
    )
}

/** The symbols around the one at [index], from the outside in, and that one. */
internal fun pathTo(symbols: List<CodeSymbol>, index: Int): List<CodeSymbol> {
    if (index !in symbols.indices) return emptyList()
    val path = mutableListOf(symbols[index])
    for (i in index - 1 downTo 0) {
        if (path.last().depth == 0) break
        if (symbols[i].depth < path.last().depth) path += symbols[i]
    }
    return path.asReversed()
}

/** [matches] are the letters that were asked for. [inside] is the symbol around it. */
internal class FoundSymbol(val index: Int, val symbol: CodeSymbol, val inside: String?, val matches: List<Int>)

/** All symbols when [query] is empty. Otherwise the best matches come first. */
internal fun findSymbols(symbols: List<CodeSymbol>, query: String): List<FoundSymbol> {
    val around = mutableListOf<String>()
    val found = mutableListOf<FoundSymbol>()
    symbols.forEachIndexed { index, symbol ->
        while (around.size > symbol.depth) around.removeAt(around.lastIndex)
        val inside = around.lastOrNull()
        around += symbol.name
        letters(symbol.name, query)?.let { found += FoundSymbol(index, symbol, inside, it) }
    }
    if (query.isEmpty()) return found
    return found.sortedBy {
        val isTogether = it.matches.last() - it.matches.first() == it.matches.lastIndex
        if (!isTogether) 2 else if (it.matches.first() == 0) 0 else 1
    }
}

/** Where the letters of [query] are in [name], together if possible. Null when they are not all there. */
private fun letters(name: String, query: String): List<Int>? {
    val start = name.indexOf(query, ignoreCase = true)
    if (start >= 0) return List(query.length) { start + it }
    val places = mutableListOf<Int>()
    var from = 0
    for (letter in query) {
        if (letter.isWhitespace()) continue
        val place = name.indexOf(letter, from, ignoreCase = true)
        if (place < 0) return null
        places += place
        from = place + 1
    }
    return places.ifEmpty { null }
}
