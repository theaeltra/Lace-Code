package io.github.theaeltra.lacecode.icons

import androidx.compose.ui.graphics.Color
import io.github.theaeltra.lacecode.text.plainJson
import io.github.theaeltra.lacecode.theme.ThemeKind
import io.github.theaeltra.lacecode.theme.ThemeProblem
import io.github.theaeltra.lacecode.theme.parseColor
import io.github.theaeltra.lacecode.theme.tidy
import org.json.JSONException
import org.json.JSONObject

/** Paths are relative to the extension. */
internal sealed interface Icon {
    data class Picture(val path: String) : Icon

    /** A character of a font. [color] is null when the theme leaves it to the app. */
    data class Letter(val font: String, val text: String, val color: Color?, val scale: Float) : Icon
}

/** The icons for one kind of color theme. All names are in lower case. */
private class Names(json: JSONObject) {
    val file = json.text("file")
    val folder = json.text("folder")
    val folderExpanded = json.text("folderExpanded")
    val rootFolder = json.text("rootFolder")
    val rootFolderExpanded = json.text("rootFolderExpanded")
    val fileNames = json.names("fileNames")
    val fileExtensions = json.names("fileExtensions")
    val languages = json.names("languageIds")
    val folderNames = json.names("folderNames")
    val folderNamesExpanded = json.names("folderNamesExpanded")
}

/** A file icon theme of a VS Code extension. A lookup without a result means that the theme has no icon for it. */
internal class IconTheme private constructor(
    private val icons: Map<String, Icon>,
    private val base: Names,
    private val light: Names?,
    private val highContrast: Names?,
) {
    val isEmpty get() = icons.isEmpty()

    /** [parent] is the name of the folder around the file, and [language] the VS Code id of its language. */
    fun file(name: String, parent: String?, language: String?, kind: ThemeKind): Icon? {
        val lower = name.lowercase()
        if (parent != null) {
            find(kind) { it.fileNames["${parent.lowercase()}/$lower"] }?.let { return it }
        }
        find(kind) { it.fileNames[lower] }?.let { return it }
        var dot = lower.indexOf('.')
        while (dot >= 0) {
            val extension = lower.substring(dot + 1)
            find(kind) { it.fileExtensions[extension] }?.let { return it }
            dot = lower.indexOf('.', dot + 1)
        }
        if (language != null) find(kind) { it.languages[language] }?.let { return it }
        return find(kind) { it.file }
    }

    fun folder(name: String, isExpanded: Boolean, isRoot: Boolean, kind: ThemeKind): Icon? {
        val lower = name.lowercase()
        if (isRoot) {
            if (isExpanded) find(kind) { it.rootFolderExpanded }?.let { return it }
            find(kind) { it.rootFolder }?.let { return it }
        } else {
            if (isExpanded) find(kind) { it.folderNamesExpanded[lower] }?.let { return it }
            find(kind) { it.folderNames[lower] }?.let { return it }
        }
        if (isExpanded) find(kind) { it.folderExpanded }?.let { return it }
        return find(kind) { it.folder }
    }

    private inline fun find(kind: ThemeKind, name: (Names) -> String?): Icon? {
        val special = if (kind.isHighContrast) highContrast else if (kind.isLight) light else null
        return special?.let(name)?.let(icons::get) ?: name(base)?.let(icons::get)
    }

    companion object {
        /** Throws a [ThemeProblem] when this is no icon theme. */
        fun read(path: String, text: String): IconTheme {
            val folder = tidy("", path).substringBeforeLast('/', "")
            try {
                val json = JSONObject(plainJson(text))
                return IconTheme(
                    icons = iconsOf(json, folder),
                    base = Names(json),
                    light = json.optJSONObject("light")?.let(::Names),
                    highContrast = json.optJSONObject("highContrast")?.let(::Names),
                )
            } catch (error: JSONException) {
                throw ThemeProblem(error.message.orEmpty())
            } catch (_: StackOverflowError) {
                throw ThemeProblem("$path is nested too deeply")
            }
        }
    }
}

private class FontFile(val path: String, val scale: Float)

private fun iconsOf(json: JSONObject, folder: String): Map<String, Icon> {
    val fonts = LinkedHashMap<String, FontFile>()
    val list = json.optJSONArray("fonts")
    for (index in 0 until (list?.length() ?: 0)) {
        val font = list?.optJSONObject(index) ?: continue
        val source = font.optJSONArray("src")?.optJSONObject(0)?.text("path") ?: continue
        fonts[font.text("id") ?: index.toString()] = FontFile(tidy(folder, source), scale(font.text("size")) ?: 1f)
    }
    val definitions = json.optJSONObject("iconDefinitions") ?: return emptyMap()
    val icons = HashMap<String, Icon>()
    for (name in definitions.keys()) {
        val definition = definitions.optJSONObject(name) ?: continue
        val picture = definition.text("iconPath")
        val letter = definition.text("fontCharacter")
        if (picture != null) {
            icons[name] = Icon.Picture(tidy(folder, picture))
        } else if (letter != null) {
            val font = definition.text("fontId")?.let(fonts::get) ?: fonts.values.firstOrNull() ?: continue
            icons[name] = Icon.Letter(
                font = font.path,
                text = character(letter) ?: continue,
                color = definition.text("fontColor")?.let(::parseColor),
                scale = scale(definition.text("fontSize")) ?: font.scale,
            )
        }
    }
    return icons
}

/** `\E001` names a character by its number. */
private fun character(text: String): String? {
    if (!text.startsWith('\\')) return text
    val code = text.drop(1).toIntOrNull(16)?.takeIf(Character::isValidCodePoint) ?: return null
    return String(Character.toChars(code))
}

private fun scale(size: String?): Float? =
    size?.takeIf { it.endsWith('%') }?.dropLast(1)?.trim()?.toFloatOrNull()
        ?.takeIf { it > 0f }?.let { (it / 100f).coerceIn(0.25f, 4f) }

private fun JSONObject.text(name: String): String? = opt(name) as? String

private fun JSONObject.names(name: String): Map<String, String> {
    val json = optJSONObject(name) ?: return emptyMap()
    val names = HashMap<String, String>(json.length() * 2)
    for (key in json.keys()) (json.opt(key) as? String)?.let { names[key.lowercase()] = it }
    return names
}
