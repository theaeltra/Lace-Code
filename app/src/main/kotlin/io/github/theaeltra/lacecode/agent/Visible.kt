package io.github.theaeltra.lacecode.agent

/**
 * [text] with every character that is not seen, or that changes the order of the others, written as
 * a mark such as `<U+202E>`. For commands, paths, and code, where such a character can make a line
 * look like another one.
 */
internal fun visible(text: String) = marked(text) { isHidden(it) || isJoiner(it) }

/** Like [visible], but leaves what emoji and right-to-left writing need. For prose. */
internal fun visibleProse(text: String) = marked(text, ::isHidden)

private inline fun marked(text: String, isMarked: (Int) -> Boolean): String {
    var result: StringBuilder? = null
    var index = 0
    while (index < text.length) {
        val code = text.codePointAt(index)
        val size = Character.charCount(code)
        if (isMarked(code)) {
            val target = result ?: StringBuilder(text.length + 16).append(text, 0, index).also { result = it }
            target.append("<U+").append(code.toString(16).uppercase().padStart(4, '0')).append('>')
        } else {
            result?.appendCodePoint(code)
        }
        index += size
    }
    return result?.toString() ?: text
}

private fun isHidden(code: Int) = when (code) {
    '\n'.code, '\t'.code -> false
    in 0x00..0x1F, in 0x7F..0x9F -> true
    0x00AD, 0x034F, 0x061C, 0x115F, 0x1160, 0x180E, 0x200B, 0x2028, 0x2029, 0x3164, 0xFEFF, 0xFFA0 -> true
    in 0x202A..0x202E, in 0x2060..0x206F, in 0xFFF9..0xFFFB, in 0xE0000..0xE0FFF -> true
    else -> false
}

/** Zero-width joiners and direction marks. */
private fun isJoiner(code: Int) = code in 0x200C..0x200F
