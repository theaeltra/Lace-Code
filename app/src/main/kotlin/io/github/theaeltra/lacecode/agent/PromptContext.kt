package io.github.theaeltra.lacecode.agent

import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostText
import org.json.JSONArray
import org.json.JSONObject

/** Something the user attached to the next message. Everything that is sent is shown to him first. */
internal sealed interface PromptContext {
    val name: String
}

/** The agent reads the file itself. */
internal data class FileContext(val path: HostPath) : PromptContext {
    override val name get() = HostText.display(path.name)
}

/** Text that is sent as it is now. */
internal data class TextContext(override val name: String, val uri: String, val text: String) : PromptContext

internal data class ImageContext(
    override val name: String,
    val mimeType: String,
    /** In Base64. */
    val data: String,
) : PromptContext

/** What went with an earlier message, as it was sent. */
internal data class StoredContext(override val name: String, val block: JSONObject) : PromptContext

/** The message for an agent. [takesFiles] tells whether it accepts embedded text. */
internal fun promptOf(text: String, context: List<PromptContext>, takesFiles: Boolean): JSONArray {
    val prompt = JSONArray().put(textBlock(text))
    for (item in context) prompt.put(blockOf(item, takesFiles))
    return prompt
}

private fun textBlock(text: String) = JSONObject().put("type", "text").put("text", text)

private fun blockOf(item: PromptContext, takesFiles: Boolean): JSONObject = when (item) {
    is FileContext ->
        JSONObject().put("type", "resource_link").put("uri", fileUri(item.path)).put("name", item.name)
    is StoredContext -> item.block
    is ImageContext ->
        JSONObject().put("type", "image").put("mimeType", item.mimeType).put("data", item.data)
    is TextContext ->
        if (takesFiles) {
            val resource = JSONObject()
                .put("uri", item.uri)
                .put("mimeType", "text/plain")
                .put("text", item.text)
            JSONObject().put("type", "resource").put("resource", resource)
        } else {
            val fence = fenceFor(item.text)
            textBlock("\n${item.name}:\n$fence\n${item.text.removeSuffix("\n")}\n$fence")
        }
}

/** Longer than every run of backticks in [text], so that the text cannot end its own block. */
private fun fenceFor(text: String): String {
    val longest = Regex("`+").findAll(text).maxOfOrNull { it.value.length } ?: 0
    return "`".repeat(maxOf(3, longest + 1))
}

internal fun fileUri(path: HostPath): String {
    val uri = StringBuilder("file://")
    for (byte in HostText.encode(path.text)) {
        val character = (byte.toInt() and 0xFF).toChar()
        if (character in 'a'..'z' || character in 'A'..'Z' || character in '0'..'9' || character in "/-._~") {
            uri.append(character)
        } else {
            uri.append('%').append((byte.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0'))
        }
    }
    return uri.toString()
}

/** A file name that is being typed after an `@`. */
internal data class Mention(val start: Int, val query: String)

internal fun mentionAt(text: String, cursor: Int): Mention? {
    var start = cursor.coerceIn(0, text.length)
    while (start > 0 && !text[start - 1].isWhitespace()) start--
    if (start >= cursor || text[start] != '@') return null
    return Mention(start, text.substring(start + 1, cursor))
}
