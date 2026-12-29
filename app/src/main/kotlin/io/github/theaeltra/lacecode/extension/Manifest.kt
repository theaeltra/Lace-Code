package io.github.theaeltra.lacecode.extension

import io.github.theaeltra.lacecode.text.plainJson
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Why an extension cannot be installed or read. */
internal enum class Flaw { Broken, Unsafe, TooLarge, WrongChecksum, NothingUsable, Unreachable }

internal class ExtensionProblem(val flaw: Flaw, detail: String? = null) : Exception(detail ?: flaw.name)

/** A color theme of an extension. [path] is relative to its folder. */
internal data class ThemePart(val id: String, val label: String, val uiTheme: String?, val path: String)

/** An icon theme of an extension. [path] is relative to its folder. */
internal data class IconPart(val id: String, val label: String, val path: String)

/** Snippets for [language], or for every language when it is null. */
internal data class SnippetPart(val language: String?, val path: String)

/** A language with the endings (such as `.js`) and names of its files. [configuration] is a path. */
internal data class LanguagePart(
    val id: String,
    val extensions: List<String>,
    val names: List<String>,
    val configuration: String?,
)

/** What Lace can use of an extension. */
internal enum class Support { Works, Partly, Program, None }

/** The parts of a `package.json` that matter here. */
internal data class Manifest(
    val publisher: String,
    val name: String,
    val version: String,
    val title: String,
    val description: String,
    val license: String?,
    val themes: List<ThemePart>,
    val iconThemes: List<IconPart>,
    val snippets: List<SnippetPart>,
    val languages: List<LanguagePart>,
    /** Has parts that VS Code uses and Lace does not. */
    val hasMore: Boolean,
    /** Contains a program, which runs in Termux once the user turned it on. */
    val hasCode: Boolean,
) {
    val id get() = "$publisher.$name".lowercase()

    /** Has something that Lace can show. */
    val isUsable
        get() = themes.isNotEmpty() || iconThemes.isNotEmpty() || snippets.isNotEmpty() ||
            languages.any { it.configuration != null }

    val support
        get() = when {
            hasCode -> Support.Program
            !isUsable -> Support.None
            hasMore -> Support.Partly
            else -> Support.Works
        }
}

/** The parts that Lace uses. */
private val USED = setOf("themes", "iconThemes", "snippets", "languages")

private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
private val VERSION = Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,127}")

/** Whether [text] can be a part of a folder name or an address. */
internal fun isExtensionName(text: String) = NAME.matches(text) && ".." !in text

/** Reads a `package.json`. [names] is the `package.nls.json` with the texts for its `%keys%`. */
internal fun readManifest(text: String, names: String?): Manifest = try {
    val json = JSONObject(plainJson(text))
    val texts = names?.let { runCatching { JSONObject(plainJson(it)) }.getOrNull() }
    val publisher = json.string("publisher").orEmpty()
    val name = json.string("name").orEmpty()
    val version = json.string("version").orEmpty()
    if (!isExtensionName(publisher) || !isExtensionName(name)) throw ExtensionProblem(Flaw.Broken)
    if (!VERSION.matches(version) || ".." in version) throw ExtensionProblem(Flaw.Broken)
    val parts = json.optJSONObject("contributes") ?: JSONObject()
    Manifest(
        publisher = publisher,
        name = name,
        version = version,
        title = translated(json.string("displayName"), texts) ?: name,
        description = translated(json.string("description"), texts).orEmpty(),
        license = json.string("license"),
        themes = themesOf(parts, texts),
        iconThemes = iconThemesOf(parts, texts),
        snippets = snippetsOf(parts),
        languages = languagesOf(parts),
        hasMore = parts.keys().asSequence().any { it !in USED && hasContent(parts.opt(it)) } ||
            json.string("browser") != null,
        hasCode = json.string("main") != null,
    )
} catch (_: JSONException) {
    throw ExtensionProblem(Flaw.Broken)
} catch (_: StackOverflowError) {
    throw ExtensionProblem(Flaw.Broken)
}

private fun themesOf(parts: JSONObject, texts: JSONObject?): List<ThemePart> {
    val themes = parts.optJSONArray("themes") ?: return emptyList()
    return List(themes.length()) { themes.optJSONObject(it) }
        .mapNotNull { theme ->
            val path = theme?.string("path") ?: return@mapNotNull null
            val label = translated(theme.string("label"), texts) ?: path.substringAfterLast('/')
            ThemePart(theme.string("id") ?: label, label, theme.string("uiTheme"), path)
        }
        .distinctBy { it.id }
}

private fun iconThemesOf(parts: JSONObject, texts: JSONObject?): List<IconPart> {
    val themes = parts.optJSONArray("iconThemes") ?: return emptyList()
    return List(themes.length()) { themes.optJSONObject(it) }
        .mapNotNull { theme ->
            val path = theme?.string("path") ?: return@mapNotNull null
            val label = translated(theme.string("label"), texts) ?: path.substringAfterLast('/')
            IconPart(theme.string("id") ?: label, label, path)
        }
        .distinctBy { it.id }
}

private fun snippetsOf(parts: JSONObject): List<SnippetPart> {
    val snippets = parts.optJSONArray("snippets") ?: return emptyList()
    return List(snippets.length()) { snippets.optJSONObject(it) }
        .mapNotNull { part -> part?.string("path")?.let { SnippetPart(part.string("language"), it) } }
}

private fun languagesOf(parts: JSONObject): List<LanguagePart> {
    val languages = parts.optJSONArray("languages") ?: return emptyList()
    return List(languages.length()) { languages.optJSONObject(it) }
        .mapNotNull { part ->
            val id = part?.string("id") ?: return@mapNotNull null
            LanguagePart(id, part.texts("extensions"), part.texts("filenames"), part.string("configuration"))
        }
}

private fun JSONObject.texts(name: String): List<String> {
    val list = optJSONArray(name) ?: return emptyList()
    return List(list.length()) { list.opt(it) as? String }.filterNotNull().filter { it.isNotBlank() }
}

private fun hasContent(part: Any?) = when (part) {
    is JSONArray -> part.length() > 0
    is JSONObject -> part.length() > 0
    else -> false
}

/** Android's `optString` turns a JSON null into the text "null". */
internal fun JSONObject.string(name: String) = (opt(name) as? String)?.takeIf { it.isNotBlank() }

private fun translated(text: String?, texts: JSONObject?): String? {
    if (text == null || text.length < 3 || !text.startsWith('%') || !text.endsWith('%')) return text
    val key = text.substring(1, text.length - 1)
    return texts?.string(key) ?: texts?.optJSONObject(key)?.string("message") ?: key
}
