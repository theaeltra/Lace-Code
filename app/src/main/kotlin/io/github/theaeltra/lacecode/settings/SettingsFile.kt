package io.github.theaeltra.lacecode.settings

import io.github.theaeltra.lacecode.text.plainJson
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** A settings file that cannot be read. [message] says where. */
internal class SettingsProblem(message: String) : Exception(message)

/** Reads a settings file with comments. An empty one has no settings. */
internal fun readSettings(text: String): JSONObject {
    val plain = plainJson(text)
    if (plain.isBlank()) return JSONObject()
    try {
        val tokens = JSONTokener(plain)
        val settings = tokens.nextValue() as? JSONObject ?: throw SettingsProblem("The file must start with {")
        if (tokens.nextClean() != '\u0000') throw SettingsProblem("There is text after the last }")
        return settings
    } catch (error: JSONException) {
        throw SettingsProblem(error.message.orEmpty())
    } catch (_: StackOverflowError) {
        throw SettingsProblem("The file is nested too deeply")
    }
}

/**
 * Sets [key] in a settings file, or removes it when [value] is null. Everything else stays as the user wrote it,
 * with its comments. A file that cannot be read is not changed.
 */
internal fun withSetting(text: String, key: String, value: Any?): String {
    readSettings(text)
    val changed = when {
        value == null -> SettingsText(text).without(key)
        plainJson(text).isBlank() -> text + (if (text.isEmpty() || text.endsWith('\n')) "" else "\n") +
            "{\n$INDENT${quoted(key)}: ${written(value)}\n}\n"
        else -> SettingsText(text).with(key, written(value))
    }
    val result = readSettings(changed)
    if (result.has(key) != (value != null)) throw SettingsProblem("$key cannot be changed in this file")
    return changed
}

private const val INDENT = "    "

private fun written(value: Any) = when (value) {
    is Boolean, is Int, is Long -> value.toString()
    is Number -> JSONObject.numberToString(value)
    is JSONObject -> value.toString()
    else -> quoted(value.toString())
}

private fun quoted(text: String) = buildString {
    append('"')
    for (char in text) {
        when {
            char == '"' || char == '\\' -> append('\\').append(char)
            char == '\n' -> append("\\n")
            char == '\t' -> append("\\t")
            char < ' ' -> append("\\u%04x".format(char.code))
            else -> append(char)
        }
    }
    append('"')
}

/** Where a setting stands: its key, its value, and the comma after it (-1 without one). */
private class Member(val key: String, val start: Int, val value: Int, val end: Int, val comma: Int) {
    val last get() = if (comma < 0) end else comma + 1
}

private class SettingsText(private val text: String) {
    private val open: Int
    private val close: Int
    private val members = ArrayList<Member>()

    init {
        var at = skip(if (text.startsWith('\uFEFF')) 1 else 0)
        expect(at, '{')
        open = at
        at = skip(at + 1)
        while (at < text.length && text[at] != '}') {
            expect(at, '"')
            val start = at
            val keyEnd = endOfString(at)
            at = skip(keyEnd)
            expect(at, ':')
            val value = skip(at + 1)
            val end = endOfValue(value)
            at = skip(end)
            val comma = if (at < text.length && text[at] == ',') at else -1
            if (comma >= 0) at = skip(comma + 1)
            members += Member(readKey(start, keyEnd), start, value, end, comma)
            if (comma < 0) break
        }
        expect(at, '}')
        close = at
    }

    fun with(key: String, value: String): String {
        members.lastOrNull { it.key == key }?.let { return text.replaceRange(it.value, it.end, value) }
        val member = "${quoted(key)}: $value"
        val last = members.lastOrNull()
        val from = last?.last ?: (open + 1)
        val result = StringBuilder(text)
        val lineEnd = lineEnd(from)
        when {
            lineEnd != null -> result.insert(lineEnd, newline(lineEnd) + indent() + member)
            last != null -> result.insert(from, " $member")
            else -> result.insert(from, "\n$INDENT$member\n")
        }
        if (last != null && last.comma < 0) result.insert(last.end, ",")
        return result.toString()
    }

    fun without(key: String): String {
        val result = StringBuilder(text)
        for (index in members.indices.reversed()) {
            val member = members[index]
            if (member.key != key) continue
            val lineStart = text.lastIndexOf('\n', member.start) + 1
            val lineEnd = text.indexOf('\n', member.last).takeIf { it >= 0 } ?: text.length
            val isAlone = lineStart > open && lineEnd < close &&
                text.substring(lineStart, member.start).isBlank() && text.substring(member.last, lineEnd).isBlank()
            if (isAlone) result.delete(lineStart, lineEnd + 1) else result.delete(member.start, member.last)
        }
        return result.toString()
    }

    private fun readKey(start: Int, end: Int) = try {
        JSONTokener(text.substring(start, end)).nextValue().toString()
    } catch (error: JSONException) {
        throw SettingsProblem(error.message.orEmpty())
    }

    private fun indent(): String {
        val first = members.firstOrNull() ?: return INDENT
        val before = text.substring(text.lastIndexOf('\n', first.start) + 1, first.start)
        return if (before.isBlank() && before.isNotEmpty()) before else INDENT
    }

    /** The end of the line at [from], behind its comment. Null when the object ends on that line. */
    private fun lineEnd(from: Int): Int? {
        var at = from
        while (at < close) {
            when {
                text[at] == '\n' -> return if (text[at - 1] == '\r') at - 1 else at
                text.startsWith("//", at) -> at = text.indexOf('\n', at).takeIf { it >= 0 } ?: return null
                text.startsWith("/*", at) -> at = endOfComment(at)
                else -> at++
            }
        }
        return null
    }

    private fun newline(lineEnd: Int) = if (text[lineEnd] == '\r') "\r\n" else "\n"

    private fun skip(from: Int): Int {
        var at = from
        while (at < text.length) {
            at = when {
                text[at].isWhitespace() -> at + 1
                text.startsWith("//", at) -> text.indexOf('\n', at).takeIf { it >= 0 } ?: text.length
                text.startsWith("/*", at) -> endOfComment(at)
                else -> return at
            }
        }
        return at
    }

    private fun endOfComment(from: Int) = text.indexOf("*/", from + 2).takeIf { it >= 0 }?.plus(2) ?: text.length

    private fun endOfString(from: Int): Int {
        var at = from + 1
        while (at < text.length && text[at] != '"') at += if (text[at] == '\\') 2 else 1
        if (at >= text.length) throw SettingsProblem("A text has no closing quote")
        return at + 1
    }

    private fun endOfValue(from: Int): Int {
        var depth = 0
        var at = from
        while (at < text.length) {
            val char = text[at]
            when {
                char == '"' -> {
                    at = endOfString(at)
                    if (depth == 0) return at
                    continue
                }

                text.startsWith("//", at) || text.startsWith("/*", at) -> {
                    if (depth == 0) return at
                    at = skip(at)
                    continue
                }

                char == '{' || char == '[' -> depth++
                depth > 0 && (char == '}' || char == ']') -> if (--depth == 0) return at + 1
                depth == 0 && (char == ',' || char == '}' || char.isWhitespace()) -> return at
            }
            at++
        }
        throw SettingsProblem("The file ends too early")
    }

    private fun expect(at: Int, char: Char) {
        if (text.getOrNull(at) != char) throw SettingsProblem("Expected $char at position $at")
    }
}
