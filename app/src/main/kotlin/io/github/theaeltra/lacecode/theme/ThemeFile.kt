package io.github.theaeltra.lacecode.theme

import androidx.compose.ui.graphics.Color
import io.github.theaeltra.lacecode.text.plainJson
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

enum class ThemeKind(val isLight: Boolean = false, val isHighContrast: Boolean = false) {
    Dark,
    Light(isLight = true),
    HighContrastDark(isHighContrast = true),
    HighContrastLight(isLight = true, isHighContrast = true),
    ;

    companion object {
        /** From `uiTheme` in a manifest or `type` in a theme file. */
        fun of(name: String?): ThemeKind? = when (name) {
            "vs-dark", "dark" -> Dark
            "vs", "light" -> Light
            "hc-black", "hcDark", "hc" -> HighContrastDark
            "hc-light", "hcLight" -> HighContrastLight
            else -> null
        }
    }
}

/** One entry of `tokenColors`. Without [scopes] it is the default for all text. */
internal class TokenRule(
    val scopes: List<String>,
    val foreground: Color?,
    /** Empty means that inherited styles end here, null that they stay. */
    val fontStyle: String?,
)

/** What a theme file says, before anything is derived. Later rules come later in [rules]. */
internal class ThemeData(val kind: ThemeKind?, val colors: Map<String, Color>, val rules: List<TokenRule>)

/** A theme file that cannot be used. The message is for the user. */
internal class ThemeProblem(message: String) : Exception(message)

/** Reads the theme at [path] and what it includes. [read] gives the text of a file of the extension. */
internal fun readTheme(path: String, read: (String) -> String): ThemeData =
    ThemeReader(read).apply { open(tidy("", path), emptyList()) }.result()

/** `#RGB`, `#RGBA`, `#RRGGBB`, or `#RRGGBBAA`. */
internal fun parseColor(text: String): Color? {
    val digits = text.trim().removePrefix("#")
    if (digits.length == text.trim().length || digits.any { it.digitToIntOrNull(16) == null }) return null
    val full = if (digits.length <= 4) digits.map { "$it$it" }.joinToString("") else digits
    return when (full.length) {
        6 -> Color(full.toLong(16) or 0xFF000000)
        8 -> Color((full.substring(6) + full.substring(0, 6)).toLong(16))
        else -> null
    }
}

/** Resolves [path] against [folder]. Both stay inside the extension. */
internal fun tidy(folder: String, path: String): String {
    val parts = ArrayDeque(folder.split('/').filter { it.isNotEmpty() })
    for (part in path.replace('\\', '/').split('/')) {
        when (part) {
            "", "." -> Unit
            ".." -> parts.removeLastOrNull() ?: throw ThemeProblem("$path is outside the extension")
            else -> parts.addLast(part)
        }
    }
    return parts.joinToString("/")
}

private class ThemeReader(private val read: (String) -> String) {
    private var kind: ThemeKind? = null
    private val colors = HashMap<String, Color>()
    private val rules = mutableListOf<TokenRule>()

    fun result() = ThemeData(kind, colors, rules)

    /** [parents] are the files that led here. */
    fun open(path: String, parents: List<String>) {
        if (path in parents) throw ThemeProblem("$path includes itself")
        if (parents.size >= MAX_DEPTH) throw ThemeProblem("Too many files include each other")
        val folder = path.substringBeforeLast('/', "")
        val file = parse(path)
        (file.opt("include") as? String)?.let { open(tidy(folder, it), parents + path) }
        ThemeKind.of(file.opt("type") as? String)?.let { kind = it }

        val given = file.optJSONObject("colors")
        for (id in given?.keys() ?: emptyList<String>().iterator()) {
            val text = given?.opt(id) as? String ?: continue
            if (text == "default") colors.remove(id) else parseColor(text)?.let { colors[id] = it }
        }
        when (val tokens = file.opt("tokenColors")) {
            is JSONArray -> addRules(tokens)
            is String -> open(tidy(folder, tokens), parents + path)
        }
        file.optJSONArray("settings")?.let { settings ->
            addRules(settings)
            addEditorColors(settings)
        }
    }

    private fun parse(path: String): JSONObject {
        val text = read(path)
        return try {
            if (text.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("<")) readPropertyList(text)
            else JSONObject(plainJson(text))
        } catch (error: JSONException) {
            throw ThemeProblem("$path: ${error.message}")
        } catch (error: SAXException) {
            throw ThemeProblem("$path: ${error.message}")
        } catch (error: StackOverflowError) {
            throw ThemeProblem("$path: nested too deeply")
        }
    }

    private fun addRules(tokens: JSONArray) {
        for (index in 0 until tokens.length()) {
            val rule = tokens.optJSONObject(index) ?: continue
            val settings = rule.optJSONObject("settings") ?: continue
            val scopes = when (val scope = rule.opt("scope")) {
                is String -> scope.split(',')
                is JSONArray -> List(scope.length()) { scope.opt(it) }.filterIsInstance<String>()
                    .flatMap { it.split(',') }

                else -> emptyList()
            }.map { it.trim() }.filter { it.isNotEmpty() }
            // An empty scope is a mistake in the theme, not a default.
            if (scopes.isEmpty() && rule.has("scope")) continue
            if (rules.size >= MAX_RULES) throw ThemeProblem("Too many rules")
            rules += TokenRule(
                scopes,
                (settings.opt("foreground") as? String)?.let(::parseColor),
                settings.opt("fontStyle") as? String,
            )
        }
    }

    /** Old themes keep the colors of the editor in the rule without a scope. */
    private fun addEditorColors(settings: JSONArray) {
        for (index in 0 until settings.length()) {
            val rule = settings.optJSONObject(index)?.takeIf { !it.has("scope") } ?: continue
            val values = rule.optJSONObject("settings") ?: continue
            for ((name, id) in OLD_NAMES) {
                (values.opt(name) as? String)?.let(::parseColor)?.let { colors[id] = it }
            }
        }
    }

    private companion object {
        const val MAX_DEPTH = 10
        const val MAX_RULES = 20_000
        val OLD_NAMES = mapOf(
            "background" to "editor.background",
            "foreground" to "editor.foreground",
            "selection" to "editor.selectionBackground",
            "lineHighlight" to "editor.lineHighlightBackground",
            "caret" to "editorCursor.foreground",
            "guide" to "editorIndentGuide.background",
            "invisibles" to "editorWhitespace.foreground",
        )
    }
}

/** A property list, the XML form of `.tmTheme` files, as JSON. */
private fun readPropertyList(text: String): JSONObject {
    // Entities are never needed here, and can grow without limit or name other files.
    if (text.contains("<!ENTITY", ignoreCase = true)) throw SAXException("entities are not allowed")
    val handler = PropertyList()
    val reader = SAXParserFactory.newInstance().newSAXParser().xmlReader
    reader.contentHandler = handler
    reader.errorHandler = handler
    reader.entityResolver = handler
    reader.parse(InputSource(StringReader(text.trimStart('\uFEFF', ' ', '\t', '\r', '\n'))))
    return handler.root ?: throw SAXException("not a theme")
}

private class PropertyList : DefaultHandler() {
    var root: JSONObject? = null
        private set
    private val open = ArrayDeque<Any>()
    private val keys = ArrayDeque<String?>()
    private val text = StringBuilder()

    /** The file names a document type on the web. It is not loaded. */
    override fun resolveEntity(publicId: String?, systemId: String?) = InputSource(StringReader(""))

    override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
        text.clear()
        when (nameOf(localName, qName)) {
            "dict" -> push(JSONObject())
            "array" -> push(JSONArray())
        }
    }

    override fun characters(characters: CharArray, start: Int, length: Int) {
        text.append(characters, start, length)
    }

    override fun endElement(uri: String?, localName: String?, qName: String?) {
        when (nameOf(localName, qName)) {
            "dict", "array" -> {
                val value = open.removeLast()
                keys.removeLast()
                if (open.isEmpty()) root = root ?: value as? JSONObject else add(value)
            }

            "key" -> if (keys.isNotEmpty()) keys[keys.lastIndex] = text.toString()
            "string" -> if (open.isNotEmpty()) add(text.toString())
        }
        text.clear()
    }

    private fun nameOf(localName: String?, qName: String?) = localName?.takeIf { it.isNotEmpty() } ?: qName

    private fun push(value: Any) {
        if (open.size >= MAX_DEPTH) throw SAXException("nested too deeply")
        open.addLast(value)
        keys.addLast(null)
    }

    private fun add(value: Any) {
        when (val parent = open.last()) {
            is JSONArray -> parent.put(value)
            is JSONObject -> keys.last()?.let { parent.put(it, value) }
        }
    }

    private companion object {
        const val MAX_DEPTH = 32
    }
}
