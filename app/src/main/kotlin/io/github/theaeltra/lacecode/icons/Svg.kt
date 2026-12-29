package io.github.theaeltra.lacecode.icons

import java.io.IOException
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

/** An element. [values] are its attributes, already overruled by its styles. */
internal class SvgNode(val name: String, val values: MutableMap<String, String>) {
    val children = ArrayList<SvgNode>()

    operator fun get(value: String): String? = values[value]

    /** The id that this element points to. */
    val target get() = (this["href"] ?: this["xlink:href"])?.trim()?.takeIf { it.startsWith("#") }?.drop(1)
}

/** The part of a picture that is shown. */
internal data class ViewBox(val left: Float, val top: Float, val width: Float, val height: Float)

internal class Svg(val root: SvgNode, val ids: Map<String, SvgNode>, val box: ViewBox)

private const val MAX_LENGTH = 1024 * 1024
private const val MAX_DEPTH = 64
private const val DEFAULT_SIZE = 16f

/** Reads a picture. Scripts, links, and entities in it are never followed. Throws an [IOException] when it is broken. */
internal fun readSvg(text: String): Svg {
    if (text.length > MAX_LENGTH || text.contains("<!ENTITY", ignoreCase = true)) throw IOException("not a usable picture")
    val handler = SvgHandler()
    try {
        val reader = SAXParserFactory.newInstance().newSAXParser().xmlReader
        reader.contentHandler = handler
        reader.errorHandler = handler
        reader.entityResolver = handler
        reader.parse(InputSource(StringReader(text.trimStart('\uFEFF', ' ', '\t', '\r', '\n'))))
    } catch (error: SAXException) {
        throw IOException(error)
    }
    val root = handler.root ?: throw IOException("no picture")
    val rules = classRules(handler.sheet.toString())
    for (node in handler.nodes) node.applyStyles(rules)
    val ids = HashMap<String, SvgNode>()
    for (node in handler.nodes) node["id"]?.let { ids.putIfAbsent(it, node) }
    return Svg(root, ids, viewBoxOf(root) ?: sizeOf(root))
}

internal fun viewBoxOf(node: SvgNode): ViewBox? {
    val numbers = readNumbers(node["viewBox"] ?: return null)
    if (numbers.size != 4 || numbers[2] <= 0 || numbers[3] <= 0) return null
    return ViewBox(numbers[0], numbers[1], numbers[2], numbers[3])
}

private fun sizeOf(node: SvgNode): ViewBox {
    fun size(name: String) = node[name]?.takeIf { '%' !in it }?.let { readNumbers(it).firstOrNull() }?.takeIf { it > 0 }
    val width = size("width")
    val height = size("height")
    return ViewBox(0f, 0f, width ?: height ?: DEFAULT_SIZE, height ?: width ?: DEFAULT_SIZE)
}

private class SvgHandler : DefaultHandler() {
    var root: SvgNode? = null
    val nodes = ArrayList<SvgNode>()
    val sheet = StringBuilder()
    private val open = ArrayDeque<SvgNode>()

    override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes) {
        if (open.size >= MAX_DEPTH) throw SAXException("nested too deeply")
        val values = HashMap<String, String>()
        for (index in 0 until attributes.length) {
            val name = attributes.getQName(index).orEmpty().ifEmpty { attributes.getLocalName(index) }
            values[name] = attributes.getValue(index)
        }
        val node = SvgNode(qName.orEmpty().ifEmpty { localName.orEmpty() }.substringAfter(':'), values)
        val parent = open.lastOrNull()
        if (parent == null) {
            if (node.name != "svg") throw SAXException("not a picture")
            root = node
        } else {
            parent.children += node
        }
        nodes += node
        open.addLast(node)
    }

    override fun characters(text: CharArray, start: Int, length: Int) {
        if (open.lastOrNull()?.name == "style") sheet.append(text, start, length)
    }

    override fun endElement(uri: String?, localName: String?, qName: String?) {
        open.removeLast()
    }

    override fun resolveEntity(publicId: String?, systemId: String?) = InputSource(StringReader(""))

}

private val COMMENT = Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)
private val RULE = Regex("([^{}]+)\\{([^{}]*)\\}")
private val CLASS = Regex("\\.[A-Za-z_][A-Za-z0-9_-]*")

/** Declarations by class name. Only selectors that are a single class count. */
internal fun classRules(sheet: String): Map<String, Map<String, String>> {
    val rules = HashMap<String, MutableMap<String, String>>()
    for (match in RULE.findAll(sheet.replace(COMMENT, ""))) {
        val declared = declarations(match.groupValues[2])
        for (selector in match.groupValues[1].split(',')) {
            val name = selector.trim()
            if (CLASS.matches(name)) rules.getOrPut(name.drop(1)) { HashMap() } += declared
        }
    }
    return rules
}

private fun declarations(text: String): Map<String, String> = buildMap {
    for (part in text.split(';')) {
        val colon = part.indexOf(':')
        if (colon > 0) put(part.take(colon).trim().lowercase(), part.drop(colon + 1).substringBefore("!important").trim())
    }
}

private fun SvgNode.applyStyles(rules: Map<String, Map<String, String>>) {
    if (rules.isNotEmpty()) {
        for (name in this["class"].orEmpty().split(' ')) rules[name]?.let { values += it }
    }
    this["style"]?.let { values += declarations(it) }
}

private val TRANSFORM = Regex("([A-Za-z]+)\\s*\\(([^)]*)\\)")

/** The matrix of a `transform` value as a, b, c, d, e, f. Unknown functions do nothing. */
internal fun matrixOf(transform: String?): FloatArray {
    var result = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f)
    for (match in TRANSFORM.findAll(transform ?: return result)) {
        val numbers = readNumbers(match.groupValues[2])
        val step = step(match.groupValues[1], numbers) ?: continue
        result = result * step
    }
    return result
}

private fun step(name: String, numbers: List<Float>): FloatArray? {
    val first = numbers.firstOrNull() ?: return null
    val second = numbers.getOrNull(1)
    val angle = Math.toRadians(first.toDouble())
    return when (name) {
        "matrix" -> if (numbers.size == 6) numbers.toFloatArray() else null
        "translate" -> floatArrayOf(1f, 0f, 0f, 1f, first, second ?: 0f)
        "scale" -> floatArrayOf(first, 0f, 0f, second ?: first, 0f, 0f)
        "skewX" -> floatArrayOf(1f, 0f, tan(angle).toFloat(), 1f, 0f, 0f)
        "skewY" -> floatArrayOf(1f, tan(angle).toFloat(), 0f, 1f, 0f, 0f)
        "rotate" -> {
            val turn = floatArrayOf(
                cos(angle).toFloat(),
                sin(angle).toFloat(),
                -sin(angle).toFloat(),
                cos(angle).toFloat(),
                0f,
                0f,
            )
            val x = second ?: 0f
            val y = numbers.getOrNull(2) ?: 0f
            floatArrayOf(1f, 0f, 0f, 1f, x, y) * turn * floatArrayOf(1f, 0f, 0f, 1f, -x, -y)
        }
        else -> null
    }
}

private operator fun FloatArray.times(other: FloatArray) = floatArrayOf(
    this[0] * other[0] + this[2] * other[1],
    this[1] * other[0] + this[3] * other[1],
    this[0] * other[2] + this[2] * other[3],
    this[1] * other[2] + this[3] * other[3],
    this[0] * other[4] + this[2] * other[5] + this[4],
    this[1] * other[4] + this[3] * other[5] + this[5],
)

private val NAMED = mapOf(
    "black" to 0x000000, "silver" to 0xC0C0C0, "gray" to 0x808080, "grey" to 0x808080, "white" to 0xFFFFFF,
    "maroon" to 0x800000, "red" to 0xFF0000, "purple" to 0x800080, "fuchsia" to 0xFF00FF, "magenta" to 0xFF00FF,
    "green" to 0x008000, "lime" to 0x00FF00, "olive" to 0x808000, "yellow" to 0xFFFF00, "navy" to 0x000080,
    "blue" to 0x0000FF, "teal" to 0x008080, "aqua" to 0x00FFFF, "cyan" to 0x00FFFF, "orange" to 0xFFA500,
    "azure" to 0xF0FFFF, "pink" to 0xFFC0CB, "brown" to 0xA52A2A, "gold" to 0xFFD700, "tomato" to 0xFF6347,
    "crimson" to 0xDC143C, "indigo" to 0x4B0082, "violet" to 0xEE82EE, "coral" to 0xFF7F50, "salmon" to 0xFA8072,
    "darkgray" to 0xA9A9A9, "darkgrey" to 0xA9A9A9, "lightgray" to 0xD3D3D3, "lightgrey" to 0xD3D3D3,
    "dimgray" to 0x696969, "dimgrey" to 0x696969, "whitesmoke" to 0xF5F5F5, "steelblue" to 0x4682B4,
    "royalblue" to 0x4169E1, "dodgerblue" to 0x1E90FF, "skyblue" to 0x87CEEB, "slategray" to 0x708090,
    "darkblue" to 0x00008B, "darkgreen" to 0x006400, "darkred" to 0x8B0000, "darkorange" to 0xFF8C00,
)

/** A color as ARGB, or null when it is not one that Lace knows. */
internal fun svgColor(value: String): Int? {
    val text = value.trim().lowercase()
    if (text.startsWith("#")) return hexColor(text.drop(1))
    if (text.startsWith("rgb") && text.endsWith(")")) return functionColor(text.substringAfter('(').dropLast(1))
    return NAMED[text]?.let { it or (0xFF shl 24) }
}

private fun hexColor(digits: String): Int? {
    if (digits.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
    val full = if (digits.length in 3..4) digits.map { "$it$it" }.joinToString("") else digits
    val number = full.toLongOrNull(16) ?: return null
    return when (full.length) {
        6 -> (number or 0xFF000000).toInt()
        8 -> ((number shr 8) or ((number and 0xFF) shl 24)).toInt()
        else -> null
    }
}

private fun functionColor(arguments: String): Int? {
    val parts = arguments.split(',', ' ', '/').filter { it.isNotBlank() }
    if (parts.size !in 3..4) return null
    val channels = parts.take(3).map { part ->
        val number = part.removeSuffix("%").toFloatOrNull() ?: return null
        (if (part.endsWith('%')) number * 2.55f else number).coerceIn(0f, 255f).roundToInt()
    }
    val alpha = parts.getOrNull(3)?.let { share(it) ?: return null } ?: 1f
    return ((alpha * 255).roundToInt() shl 24) or (channels[0] shl 16) or (channels[1] shl 8) or channels[2]
}

/** A number from 0 to 1, or a percentage. */
internal fun share(text: String): Float? {
    val number = text.trim().removeSuffix("%").toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
    return (if (text.trim().endsWith('%')) number / 100 else number).coerceIn(0f, 1f)
}
