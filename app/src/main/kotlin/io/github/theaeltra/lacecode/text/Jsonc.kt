package io.github.theaeltra.lacecode.text

/** Removes what VS Code allows in its files and JSON does not: comments and trailing commas. */
internal fun plainJson(text: String): String {
    val out = StringBuilder(text.length)
    var at = if (text.startsWith('\uFEFF')) 1 else 0
    // Where a comma stands in the output while no value has followed it.
    var comma = -1
    while (at < text.length) {
        val char = text[at]
        when {
            char == '"' -> {
                var end = at + 1
                while (end < text.length && text[end] != '"') end += if (text[end] == '\\') 2 else 1
                end = minOf(end + 1, text.length)
                out.append(text, at, end)
                at = end
                comma = -1
            }

            text.startsWith("//", at) -> at = text.indexOf('\n', at).takeIf { it >= 0 } ?: text.length

            text.startsWith("/*", at) -> {
                at = text.indexOf("*/", at + 2).takeIf { it >= 0 }?.plus(2) ?: text.length
                out.append(' ')
            }

            else -> {
                if ((char == ']' || char == '}') && comma >= 0) out.setCharAt(comma, ' ')
                if (char == ',') comma = out.length else if (!char.isWhitespace()) comma = -1
                out.append(char)
                at++
            }
        }
    }
    return out.toString()
}
