package io.github.theaeltra.lacecode.agent

import io.github.theaeltra.lacecode.host.HostPath
import java.net.URLDecoder

/**
 * Reads a whole Markdown file for its preview. Compared to [readMarkdown], lines of a paragraph are joined, tables
 * keep their cells, and the HTML that is common in such files is understood. Nothing in it is run or loaded.
 */
internal fun readDocument(source: String): List<Block> {
    val text = source.removePrefix("\uFEFF").replace("\r\n", "\n")
    val front = frontMatter(text)
    val blocks = readMarkdown(plainDocument(if (front == null) text else text.substring(front.second)), isDocument = true)
    return if (front == null) blocks else listOf(Block.Code("yaml", visible(front.first))) + blocks
}

internal fun isMarkdown(name: String) =
    name.substringAfterLast('.', "").lowercase() in setOf("md", "markdown", "mdown", "mkd", "mdx")

/** The settings at the start of a file between lines of `---`, and where the text goes on. */
private fun frontMatter(text: String): Pair<String, Int>? {
    if (!text.startsWith("---\n")) return null
    val end = text.indexOf("\n---\n", startIndex = 3)
    return if (end < 4) null else text.substring(4, end) to end + 5
}

private val DEFINITION = Regex("^ {0,3}\\[([^\\]\\n^][^\\]\\n]*)\\]:\\s*<?([^\\s>]+)>?(?:\\s+[\"'(].*)?$")
private val TAG = Regex("<(/?)([A-Za-z][A-Za-z0-9]*)((?:[\\s/][^<>]*)?)>")
private val CODE = Regex("`[^`\\n]+`")
private val SHORT_REFERENCE = Regex("\\[([^\\[\\]\\n]+)\\](?:\\[\\])?(?![\\[(:])")
private val LONG_REFERENCE = Regex("\\] ?\\[([^\\[\\]\\n]+)\\]")
private val ENTITY = Regex("&(#\\d{1,7}|#[xX][0-9a-fA-F]{1,6}|[a-zA-Z]{2,8});")

private val ENTITIES = mapOf(
    "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ", "copy" to "©",
    "reg" to "®", "trade" to "™", "mdash" to "—", "ndash" to "–", "hellip" to "…", "rarr" to "→", "larr" to "←",
    "middot" to "·", "bull" to "•", "times" to "×",
)

/** Signs that are written around a text instead of the tag. */
private val SIGNS = mapOf(
    "b" to "**", "strong" to "**", "i" to "*", "em" to "*", "s" to "~~", "del" to "~~", "strike" to "~~",
    "code" to "`", "kbd" to "`", "samp" to "`", "tt" to "`",
)

/** Tags that start and end a paragraph. */
private val BLOCKS = setOf(
    "p", "div", "center", "details", "ul", "ol", "blockquote", "figure", "figcaption", "section", "table", "tr", "pre",
)

/** Tags without a meaning here. Every other name stays as it is, because it is probably no tag, as in `List<String>`. */
private val SILENT = setOf(
    "span", "font", "sub", "sup", "u", "ins", "small", "big", "picture", "source", "thead", "tbody", "td", "th", "mark",
    "abbr", "video", "br", "img", "hr", "a", "li", "summary", "h1", "h2", "h3", "h4", "h5", "h6",
)

/** Turns HTML and reference links into plain Markdown. Code is left alone. */
private fun plainDocument(source: String): String {
    val definitions = HashMap<String, String>()
    val parts = ArrayList<Pair<Boolean, StringBuilder>>()
    var fence: String? = null
    for (line in source.split('\n')) {
        val text = line.trimStart()
        val open = fence
        val isCode = if (open != null) {
            val end = text.trimEnd()
            if (end.length >= open.length && end.all { it == open[0] }) fence = null
            true
        } else {
            fence = fenceOf(text)
            fence != null
        }
        if (!isCode) {
            val definition = DEFINITION.matchEntire(line)
            if (definition != null) {
                definitions.putIfAbsent(definition.groupValues[1].lowercase(), definition.groupValues[2])
                continue
            }
        }
        if (parts.lastOrNull()?.first != isCode) parts += isCode to StringBuilder()
        parts.last().second.append(line).append('\n')
    }
    val html = HtmlReader()
    return buildString {
        for ((isCode, part) in parts) {
            if (isCode) append(part) else append(html.read(withReferences(withoutComments(part.toString()), definitions)))
        }
    }
}

private fun withoutComments(text: String): String {
    var start = text.indexOf("<!--")
    if (start < 0) return text
    return buildString {
        var index = 0
        while (start >= 0) {
            val end = text.indexOf("-->", start + 4)
            if (end < 0) break
            append(text, index, start)
            index = end + 3
            start = text.indexOf("<!--", index)
        }
        append(text, index, text.length)
    }
}

/** Runs [change] on everything that is not code. */
private inline fun outsideCode(text: String, change: (String) -> String): String = buildString {
    var index = 0
    for (code in CODE.findAll(text)) {
        append(change(text.substring(index, code.range.first)))
        append(code.value)
        index = code.range.last + 1
    }
    append(change(text.substring(index)))
}

private fun withReferences(text: String, definitions: Map<String, String>): String {
    if (definitions.isEmpty()) return text
    val long = LONG_REFERENCE.replace(text) { match ->
        definitions[match.groupValues[1].lowercase()]?.let { "]($it)" } ?: match.value
    }
    return outsideCode(long) { part ->
        SHORT_REFERENCE.replace(part) { match ->
            val name = match.groupValues[1]
            definitions[name.lowercase()]?.let { "[$name]($it)" } ?: match.value
        }
    }
}

private class HtmlReader {
    /** Where the links that are open lead. Null for one without an address. */
    private val links = ArrayList<String?>()

    fun read(text: String): String {
        if ('<' !in text && '&' !in text) return text
        // A tag over several lines is put on one, so that the lines below can be read alone.
        val joined = TAG.replace(text) { if (isTag(it.groupValues[2])) it.value.replace('\n', ' ') else it.value }
        return joined.split('\n').joinToString("\n") { line ->
            val isRow = line.trimStart().startsWith("|")
            outsideCode(line) { part ->
                val plain = TAG.replace(part) { tag ->
                    val name = tag.groupValues[2].lowercase()
                    if (isTag(name)) replacement(name, tag.groupValues[1].isNotEmpty(), tag.groupValues[3], isRow) else tag.value
                }
                ENTITY.replace(plain) { decoded(it.groupValues[1]) ?: it.value }
            }
        }
    }

    private fun isTag(name: String) = name.lowercase().let { it in SIGNS || it in BLOCKS || it in SILENT }

    private fun replacement(name: String, isEnd: Boolean, attributes: String, isRow: Boolean): String {
        SIGNS[name]?.let { return it }
        if (name == "img") return picture(attributes)
        if (name == "a") return link(isEnd, attributes)
        if (isRow) return if (name == "br") " " else ""
        return when {
            name == "br" -> "\\\n"
            name == "hr" -> "\n\n---\n\n"
            name == "li" -> if (isEnd) "\n" else "\n- "
            name == "td" || name == "th" -> if (isEnd) "  " else ""
            name == "summary" -> if (isEnd) "**\n\n" else "\n\n**"
            name.length == 2 && name[0] == 'h' -> if (isEnd) "\n\n" else "\n\n" + "#".repeat(name[1].digitToInt()) + " "
            name in BLOCKS -> "\n\n"
            else -> ""
        }
    }

    /** The width goes where Markdown has a title, see [readPictures]. */
    private fun picture(attributes: String): String {
        val source = attribute(attributes, "src")?.replace(" ", "%20") ?: return ""
        val name = attribute(attributes, "alt")?.filter { it != '[' && it != ']' }.orEmpty()
        val width = attribute(attributes, "width")?.removeSuffix("px")?.toIntOrNull()
        return "![$name]($source${if (width == null) "" else " \"=$width\""})"
    }

    private fun link(isEnd: Boolean, attributes: String): String {
        if (isEnd) return links.removeLastOrNull()?.let { "]($it)" }.orEmpty()
        val address = attribute(attributes, "href")?.replace(" ", "%20")
        links += address
        return if (address == null) "" else "["
    }

    private fun attribute(text: String, name: String): String? {
        val match = Regex("(?:^|\\s)$name\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'>]+))", RegexOption.IGNORE_CASE)
            .find(text) ?: return null
        val value = match.groupValues.drop(1).first { it.isNotEmpty() || match.groupValues.drop(1).all(String::isEmpty) }
        return ENTITY.replace(value) { decoded(it.groupValues[1]) ?: it.value }.trim().ifEmpty { null }
    }

    private fun decoded(name: String): String? {
        if (!name.startsWith("#")) return ENTITIES[name]
        val code = if (name[1] == 'x' || name[1] == 'X') name.drop(2).toIntOrNull(16) else name.drop(1).toIntOrNull()
        if (code == null || !Character.isValidCodePoint(code) || code < 32) return null
        val text = String(Character.toChars(code))
        // The writer wanted the sign itself, not what it does in Markdown.
        return if (text in "\\`*_[]#|<>") "\\" + text else text
    }
}

/** Every part has a limit and is never read twice, so that a long text full of brackets takes no time. */
private val PICTURE = Regex(
    "(\\[)?\\s{0,99}+!\\[([^\\]\\n]{0,500}+)\\]\\(\\s{0,99}+<?([^)\\s>]{1,2000}+)(?=[)\\s>])>?([^)\\n]{0,300}+)\\)" +
        "(?:\\s{0,99}+\\]\\(\\s{0,99}+<?([^)\\s>]{1,2000}+)(?=[)\\s>])>?[^)\\n]{0,300}+\\))?",
)
private val WIDTH = Regex("\"=(\\d{1,5})\"")

/** The pictures of a paragraph that has nothing else, or null. Those from the web become links. */
internal fun readPictures(paragraph: String, rich: (String) -> RichText): List<Block>? {
    if ("![" !in paragraph) return null
    val found = PICTURE.findAll(paragraph).toList()
    if (found.isEmpty() || PICTURE.replace(paragraph, "").isNotBlank()) return null
    val blocks = ArrayList<Block>()
    val web = ArrayList<String>()
    fun endWeb() {
        if (web.isNotEmpty()) blocks += Block.Paragraph(rich(web.joinToString("  ")))
        web.clear()
    }
    for (match in found) {
        val (_, name, source, rest, link) = match.destructured
        if (isFromWeb(source)) {
            web += "[${name.ifBlank { source.substringAfterLast('/').ifEmpty { source } }}](${link.ifEmpty { source }})"
        } else {
            endWeb()
            val width = WIDTH.find(rest)?.groupValues?.get(1)?.toInt()
            blocks += Block.Picture(name, source, link.ifEmpty { null }, width)
        }
    }
    endWeb()
    return blocks
}

private fun isFromWeb(source: String) = source.startsWith("//") || Regex("^[A-Za-z][A-Za-z0-9+.-]*:").containsMatchIn(source)

/** Where [path] in a document in [folder] leads. As on GitHub, one that starts with `/` counts from the project. */
internal fun documentPath(path: String, folder: HostPath, root: HostPath, home: HostPath?): String {
    val text = path.substringBefore('?')
    val plain = runCatching { URLDecoder.decode(text.replace("+", "%2B"), "UTF-8") }.getOrDefault(text)
    if (!plain.startsWith("/")) return absolute(plain, folder, home)
    val full = absolute(plain, root, home)
    return if (HostPath(full).isIn(root)) full else absolute(plain.drop(1), root, home)
}

/** The block with the heading that `#anchor` means, or -1. */
internal fun headingAt(blocks: List<Block>, anchor: String): Int {
    val wanted = runCatching { URLDecoder.decode(anchor.replace("+", "%2B"), "UTF-8") }.getOrDefault(anchor).lowercase()
    val seen = HashMap<String, Int>()
    return blocks.indexOfFirst { block ->
        if (block !is Block.Heading) return@indexOfFirst false
        val name = block.text.text.trim().lowercase()
            .filter { it.isLetterOrDigit() || it == '-' || it == '_' || it == ' ' }
            .replace(' ', '-')
        val count = seen.getOrDefault(name, 0)
        seen[name] = count + 1
        (if (count == 0) name else "$name-$count") == wanted
    }
}

/** Shrinks the widest columns first until all fit into [room], but none below [least]. */
internal fun fitColumns(widths: List<Float>, room: Float, least: Float): List<Float> {
    if (widths.sum() <= room) return widths
    var rest = room
    var cap = room
    for ((index, width) in widths.sorted().withIndex()) {
        cap = rest / (widths.size - index)
        if (width > cap) break
        rest -= width
    }
    return widths.map { it.coerceAtMost(cap.coerceAtLeast(least)) }
}
