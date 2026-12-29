package io.github.theaeltra.lacecode.agent

/** A part of a message, drawn with native text. HTML stays text, and pictures become links. */
internal sealed interface Block {
    data class Paragraph(val text: RichText) : Block
    data class Heading(val level: Int, val text: RichText) : Block
    data class ListItem(val depth: Int, val marker: String, val text: RichText) : Block
    data class Quote(val text: RichText) : Block
    data class Code(val language: String?, val text: String) : Block

    /** A table as lines of equal width, for a monospaced font. */
    data class Table(val text: String) : Block

    /** A table of a document. [header] is empty when all its cells are. */
    data class Grid(val header: List<RichText>, val rows: List<List<RichText>>) : Block

    /** A picture of a document. [source] is a path as it is written there. */
    data class Picture(val name: String, val source: String, val link: String?, val width: Int?) : Block
    data object Rule : Block
}

internal enum class MarkKind { Bold, Italic, Strike, Code, Link }

/** [start] and [end] are positions in the text. [url] is set for links. */
internal data class Mark(val start: Int, val end: Int, val kind: MarkKind, val url: String? = null)

internal data class RichText(val text: String, val marks: List<Mark> = emptyList())

/** Reads the common part of Markdown. An unfinished text, as it arrives from an agent, is fine. */
internal fun readMarkdown(source: String, isDocument: Boolean = false): List<Block> = BlockReader(source, isDocument).read()

private class BlockReader(source: String, private val isDocument: Boolean) {
    private val lines = source.replace("\r\n", "\n").split('\n')
    private val blocks = ArrayList<Block>()

    /** Lines of a paragraph, list item, or quote that may go on. */
    private val pending = ArrayList<String>()
    private var finish: (RichText) -> Block = Block::Paragraph
    private var isQuote = false
    private var isItem = false

    /** Indents of the list items that the next one can belong to. */
    private val indents = ArrayList<Int>()

    fun read(): List<Block> {
        var index = 0
        while (index < lines.size) {
            val line = lines[index]
            val text = line.trimStart()
            val indent = line.length - text.length
            val fence = fenceOf(text)
            val item = if (fence == null && !isRule(text)) itemOf(text) else null
            when {
                text.isBlank() -> flush()
                fence != null -> {
                    flush()
                    index = readCode(index, indent, fence)
                    continue
                }
                isDocument && isUnderline(text) -> {
                    val level = if (text[0] == '=') 1 else 2
                    finish = { Block.Heading(level, it) }
                    leaveList()
                }
                isRule(text) -> {
                    leaveList()
                    blocks += Block.Rule
                }
                headingLevel(text) > 0 -> {
                    leaveList()
                    val level = headingLevel(text)
                    blocks += Block.Heading(level, rich(text.drop(level).trim().trimEnd('#').trimEnd()))
                }
                text.startsWith(">") -> {
                    if (!isQuote) {
                        flush()
                        isQuote = true
                        finish = Block::Quote
                    }
                    pending += line(text.trimStart('>', ' '))
                }
                item != null -> {
                    flush()
                    startItem(indent, item)
                }
                '|' in text && lines.getOrNull(index + 1)?.let(::isTableRule) == true -> {
                    leaveList()
                    index = readTable(index)
                    continue
                }
                else -> {
                    if (isQuote) flush()
                    if (pending.isEmpty() && indent == 0) indents.clear()
                    pending += line(text)
                }
            }
            index++
        }
        flush()
        return blocks
    }

    private fun flush() {
        if (pending.isNotEmpty()) {
            val text = if (isDocument) joined() else pending.joinToString("\n")
            val pictures = if (isDocument && !isQuote && !isItem) readPictures(text, ::rich) else null
            if (pictures != null) blocks += pictures else blocks += finish(rich(text))
        }
        pending.clear()
        finish = Block::Paragraph
        isQuote = false
        isItem = false
    }

    /** A line that ends with a backslash or two blanks is broken there. In a document all others are joined. */
    private fun line(text: String): String {
        val plain = text.trimEnd()
        if (!isDocument) return plain
        return when {
            plain.endsWith("\\") -> plain.dropLast(1).trimEnd() + "\n"
            text.endsWith("  ") -> plain + "\n"
            else -> plain
        }
    }

    private fun joined() = buildString {
        for (line in pending) {
            if (isNotEmpty() && !endsWith('\n')) append(' ')
            append(line)
        }
    }.trim()

    /** Whether [text] makes a heading of the paragraph above it. */
    private fun isUnderline(text: String): Boolean {
        val line = text.trimEnd()
        return line.isNotEmpty() && pending.isNotEmpty() && !isQuote && !isItem && (line.all { it == '=' } || line.all { it == '-' })
    }

    private fun leaveList() {
        flush()
        indents.clear()
    }

    private fun startItem(indent: Int, item: Pair<String, String>) {
        while (indents.isNotEmpty() && indents.last() >= indent) indents.removeAt(indents.lastIndex)
        val depth = indents.size.coerceAtMost(MAX_DEPTH)
        indents += indent
        val (marker, text) = item
        val (sign, rest) = when {
            text.startsWith("[ ] ") -> "☐" to text.drop(4)
            text.startsWith("[x] ", ignoreCase = true) -> "☑" to text.drop(4)
            else -> marker to text
        }
        finish = { Block.ListItem(depth, sign, it) }
        isItem = true
        pending += rest
    }

    /** Reads the code after the fence in [start], and returns the line that follows it. */
    private fun readCode(start: Int, indent: Int, fence: String): Int {
        val language = lines[start].trimStart().drop(fence.length).trim().takeWhile { !it.isWhitespace() && it != '{' }
        val code = ArrayList<String>()
        var index = start + 1
        while (index < lines.size) {
            val line = lines[index++]
            val end = line.trim()
            if (end.length >= fence.length && end.all { it == fence[0] }) break
            code += line.drop(line.take(indent).takeWhile { it == ' ' }.length)
        }
        blocks += Block.Code(language.ifEmpty { null }, visible(code.joinToString("\n")))
        return index
    }

    private fun readTable(start: Int): Int {
        if (isDocument) return readGrid(start)
        val rows = arrayListOf(cells(lines[start]))
        var index = start + 2
        while (index < lines.size && '|' in lines[index]) rows += cells(lines[index++])
        val widths = IntArray(rows.maxOf { it.size }) { column -> rows.maxOf { width(it.getOrElse(column) { "" }) } }
        fun row(cells: List<String>) = widths.indices.joinToString(" │ ") { column ->
            val cell = cells.getOrElse(column) { "" }
            cell + " ".repeat(widths[column] - width(cell))
        }.trimEnd()
        val text = buildList {
            add(row(rows[0]))
            add(widths.joinToString("─┼─") { "─".repeat(it) })
            for (cells in rows.drop(1)) add(row(cells))
        }
        blocks += Block.Table(text.joinToString("\n"))
        return index
    }

    private fun readGrid(start: Int): Int {
        fun row(line: String) = parts(line).map(::rich)
        val header = row(lines[start])
        val rows = ArrayList<List<RichText>>()
        var index = start + 2
        while (index < lines.size && '|' in lines[index]) rows += row(lines[index++])
        blocks += Block.Grid(if (header.all { it.text.isBlank() }) emptyList() else header, rows)
        return index
    }

    private fun cells(line: String) = parts(line).map { rich(it).text }

    private fun parts(line: String): List<String> {
        val cells = ArrayList<String>()
        val cell = StringBuilder()
        val text = line.trim().removePrefix("|")
        var index = 0
        while (index < text.length) {
            val character = text[index]
            when {
                character == '\\' && text.getOrNull(index + 1) == '|' -> {
                    cell.append('|')
                    index++
                }
                character == '|' -> {
                    cells += cell.toString().trim()
                    cell.clear()
                }
                else -> cell.append(character)
            }
            index++
        }
        if (cell.isNotBlank()) cells += cell.toString().trim()
        return cells
    }

    private fun width(text: String) = text.codePointCount(0, text.length)

    private fun rich(text: String) = readInline(visibleProse(text))
}

private const val MAX_DEPTH = 6

internal fun fenceOf(text: String): String? {
    val sign = text.firstOrNull()?.takeIf { it == '`' || it == '~' } ?: return null
    val fence = text.takeWhile { it == sign }
    // "```a```" on one line is code inside a paragraph.
    return fence.takeIf { it.length >= 3 && (sign == '~' || '`' !in text.drop(it.length)) }
}

private fun isRule(text: String): Boolean {
    val sign = text.firstOrNull()?.takeIf { it == '-' || it == '*' || it == '_' } ?: return false
    return text.all { it == sign || it.isWhitespace() } && text.count { it == sign } >= 3
}

private fun headingLevel(text: String): Int {
    val level = text.takeWhile { it == '#' }.length
    return if (level in 1..6 && (text.length == level || text[level] == ' ')) level else 0
}

/** The marker and the text of a list item. */
private fun itemOf(text: String): Pair<String, String>? {
    if (text.length >= 2 && text[0] in "-*+" && text[1] == ' ') return "•" to text.drop(2).trim()
    val digits = text.take(10).takeWhile { it in '0'..'9' }.length
    if (digits !in 1..9 || text.length < digits + 2) return null
    if (text[digits] !in ".)" || text[digits + 1] != ' ') return null
    return text.take(digits + 1) to text.drop(digits + 2).trim()
}

private fun isTableRule(line: String) =
    '-' in line && '|' in line && line.all { it == '|' || it == '-' || it == ':' || it.isWhitespace() }

/** Reads bold, italic, struck, code, and links in one pass over [source]. */
internal fun readInline(source: String): RichText = InlineReader(source).read()

private class InlineReader(private val source: String) {
    /** A piece of the text. Signs that turned out to be marks are hidden. */
    private class Piece(val text: String, var isHidden: Boolean = false)

    /** Goes from after the piece [first] to before the piece [last]. */
    private class Range(val first: Int, val last: Int, val kind: MarkKind, val url: String? = null)

    private val pieces = ArrayList<Piece>()
    private val ranges = ArrayList<Range>()
    private val plain = StringBuilder()

    /** The piece that opened each kind of emphasis, by its sign. */
    private val opened = HashMap<String, Int>()
    private val brackets = ArrayList<Int>()

    /** Lengths of backtick runs that have no partner in the rest of the text. */
    private val lonely = HashSet<Int>()
    private var index = 0

    fun read(): RichText {
        while (index < source.length) {
            val character = source[index]
            when {
                character == '\\' && source.getOrNull(index + 1)?.let(::isPunctuation) == true -> {
                    plain.append(source[index + 1])
                    index += 2
                }
                character == '`' -> readCode()
                character == '*' || character == '_' || character == '~' -> readEmphasis(character)
                character == '[' -> {
                    val isPicture = plain.endsWith("!")
                    if (isPicture) plain.setLength(plain.length - 1)
                    brackets += add(if (isPicture) "![" else "[")
                    index++
                }
                character == ']' -> closeLink()
                character == 'h' && isUrlStart() -> readUrl()
                else -> {
                    plain.append(character)
                    index++
                }
            }
        }
        endPlain()
        return result()
    }

    private fun result(): RichText {
        val starts = IntArray(pieces.size + 1)
        val text = StringBuilder()
        for ((position, piece) in pieces.withIndex()) {
            starts[position] = text.length
            if (!piece.isHidden) text.append(piece.text)
        }
        starts[pieces.size] = text.length
        val marks = ranges.mapNotNull {
            Mark(starts[it.first + 1], starts[it.last], it.kind, it.url).takeIf { mark -> mark.end > mark.start }
        }
        return RichText(text.toString(), marks.sortedBy { it.start })
    }

    private fun endPlain() {
        if (plain.isEmpty()) return
        pieces += Piece(plain.toString())
        plain.clear()
    }

    private fun add(text: String, isHidden: Boolean = false): Int {
        endPlain()
        pieces += Piece(text, isHidden)
        return pieces.lastIndex
    }

    /** Adds [text] with a mark of its own. */
    private fun addMarked(text: String, kind: MarkKind, url: String? = null) {
        val first = add("", isHidden = true)
        add(text)
        ranges += Range(first, add("", isHidden = true), kind, url)
    }

    private fun readCode() {
        val size = runLength('`')
        val start = index + size
        val end = if (size in lonely) -1 else endOfCode(start, size)
        if (end < 0) {
            lonely += size
            plain.append(source, index, start)
            index = start
            return
        }
        val code = source.substring(start, end).replace('\n', ' ')
        val isPadded = code.length > 2 && code.startsWith(' ') && code.endsWith(' ') && code.isNotBlank()
        addMarked(visible(if (isPadded) code.substring(1, code.length - 1) else code), MarkKind.Code)
        index = end + size
    }

    private fun endOfCode(start: Int, size: Int): Int {
        var position = start
        while (true) {
            position = source.indexOf('`', position)
            if (position < 0) return -1
            var end = position
            while (end < source.length && source[end] == '`') end++
            if (end - position == size) return position
            position = end
        }
    }

    private fun readEmphasis(sign: Char) {
        val size = runLength(sign)
        val before = source.getOrNull(index - 1)
        val after = source.getOrNull(index + size)
        val run = source.substring(index, index + size)
        index += size
        val isKnown = if (sign == '~') size == 2 else size <= 3
        // An underscore inside a name such as `my_file_name` is only a letter.
        val isInWord = sign == '_' && before?.isLetterOrDigit() == true && after?.isLetterOrDigit() == true
        val opens = after != null && !after.isWhitespace() && (sign != '_' || before?.isLetterOrDigit() != true)
        val closes = before != null && !before.isWhitespace() && (sign != '_' || after?.isLetterOrDigit() != true)
        if (!isKnown || isInWord || (!opens && !closes)) {
            plain.append(run)
            return
        }
        // The inner sign of three is the single one, so that `***a***` opens and closes evenly.
        for (part in if (size == 3) listOf(run.take(2), run.take(1)) else listOf(run)) {
            val piece = add(part)
            val partner = opened[part]
            if (closes && partner != null) {
                val kind = when {
                    sign == '~' -> MarkKind.Strike
                    part.length == 2 -> MarkKind.Bold
                    else -> MarkKind.Italic
                }
                ranges += Range(partner, piece, kind)
                pieces[partner].isHidden = true
                pieces[piece].isHidden = true
                opened -= part
            } else if (opens) {
                opened[part] = piece
            }
        }
    }

    /** The end of `[text](address)`, if the bracket at [index] is one. */
    private fun closeLink() {
        val open = brackets.removeLastOrNull()
        val end = if (open != null && source.getOrNull(index + 1) == '(') endOfAddress(index + 2) else -1
        if (open == null || end < 0) {
            plain.append(']')
            index++
            return
        }
        val url = source.substring(index + 2, end).trim().substringBefore(' ').removeSurrounding("<", ">")
        val close = add("]", isHidden = true)
        pieces[open].isHidden = true
        while (ranges.lastOrNull()?.let { it.kind == MarkKind.Link && it.first > open } == true) ranges.removeAt(ranges.lastIndex)
        if (url.isNotEmpty()) ranges += Range(open, close, MarkKind.Link, url)
        brackets.clear()
        index = end + 1
    }

    private fun endOfAddress(start: Int): Int {
        var depth = 0
        for (position in start until minOf(source.length, start + MAX_ADDRESS)) {
            when (source[position]) {
                '\n' -> return -1
                '(' -> depth++
                ')' -> if (depth-- == 0) return position
            }
        }
        return -1
    }

    private fun isUrlStart() = source.getOrNull(index - 1)?.isLetterOrDigit() != true &&
        (source.startsWith("https://", index) || source.startsWith("http://", index))

    private fun readUrl() {
        var end = index
        while (end < source.length && !source[end].isWhitespace() && source[end] !in "<>\"`[]") end++
        while (end > index && source[end - 1] in ".,;:!?'*_~)") {
            val isBalanced = source[end - 1] == ')' &&
                source.substring(index, end).let { url -> url.count { it == '(' } >= url.count { it == ')' } }
            if (isBalanced) break
            end--
        }
        val url = source.substring(index, end)
        addMarked(url, MarkKind.Link, url)
        index = end
    }

    private fun runLength(sign: Char): Int {
        var end = index
        while (end < source.length && source[end] == sign) end++
        return end - index
    }

    private fun isPunctuation(character: Char) = character in "\\`*_{}[]()#+-.!|<>~\"'&/:;,?=@$%^"

    private companion object {
        const val MAX_ADDRESS = 2_000
    }
}
