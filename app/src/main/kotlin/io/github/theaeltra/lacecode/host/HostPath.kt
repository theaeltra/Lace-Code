package io.github.theaeltra.lacecode.host

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import org.json.JSONObject

/**
 * An absolute path in Termux, or one starting with `~`. File names can hold
 * bytes that are not UTF-8. See [HostText] for how [text] keeps them.
 */
@JvmInline
value class HostPath(val text: String) {
    val name: String get() = text.substringAfterLast('/').ifEmpty { text }

    val parent: HostPath?
        get() {
            val end = text.lastIndexOf('/')
            return when {
                end < 0 || text == "/" -> null
                end == 0 -> HostPath("/")
                else -> HostPath(text.substring(0, end))
            }
        }

    fun child(name: String) = HostPath(if (text.endsWith('/')) text + name else "$text/$name")

    /** True for the folder itself as well. */
    fun isIn(folder: HostPath) =
        text == folder.text || text.startsWith(if (folder.text.endsWith('/')) folder.text else folder.text + "/")

    /** This path after [from] moved to [to]. Unchanged when it is not in [from]. */
    fun moved(from: HostPath, to: HostPath) =
        if (isIn(from)) HostPath(to.text + text.substring(from.text.length)) else this

    fun relativeTo(folder: HostPath) =
        if (this != folder && isIn(folder)) text.substring(folder.text.length).trimStart('/') else text

    /** With `~` for the home folder. */
    fun display(home: HostPath?) =
        HostText.display(if (home != null && isIn(home)) "~" + text.substring(home.text.length) else text)

    fun json(): Any = HostText.json(text)
}

/**
 * Text that keeps every byte: a byte that is not part of valid UTF-8 becomes a
 * lone surrogate from U+DC80 to U+DCFF, which cannot come from valid text.
 */
object HostText {
    private const val ESCAPE = 0xDC00

    fun decode(bytes: ByteArray): String {
        val input = ByteBuffer.wrap(bytes)
        val output = CharBuffer.allocate(bytes.size)
        val decoder = Charsets.UTF_8.newDecoder()
        while (true) {
            val result = decoder.decode(input, output, true)
            if (!result.isError) break
            repeat(result.length()) {
                val byte = input.get().toInt() and 0xFF
                output.put(if (byte < 0x80) byte.toChar() else (ESCAPE + byte).toChar())
            }
        }
        output.flip()
        return output.toString()
    }

    fun encode(text: String): ByteArray {
        val bytes = ByteArrayOutputStream(text.length + 8)
        var start = 0
        for (index in text.indices) {
            if (!isEscape(text, index)) continue
            bytes.write(text.substring(start, index).toByteArray())
            bytes.write(text[index].code - ESCAPE)
            start = index + 1
        }
        bytes.write(text.substring(start).toByteArray())
        return bytes.toByteArray()
    }

    /** What `WirePath` expects: text, or `{"raw": "<hex>"}`. */
    fun json(text: String): Any {
        if (text.indices.none { isEscape(text, it) }) return text
        val hex = encode(text).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return JSONObject().put("raw", hex)
    }

    fun fromJson(value: Any): String = when (value) {
        is JSONObject -> decode(value.getString("raw").chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        else -> value.toString()
    }

    fun display(text: String): String {
        if (text.indices.none { isEscape(text, it) }) return text
        return String(CharArray(text.length) { if (isEscape(text, it)) '\uFFFD' else text[it] })
    }

    private fun isEscape(text: String, index: Int): Boolean {
        val code = text[index].code
        if (code !in ESCAPE + 0x80..ESCAPE + 0xFF) return false
        return index == 0 || !text[index - 1].isHighSurrogate()
    }
}
