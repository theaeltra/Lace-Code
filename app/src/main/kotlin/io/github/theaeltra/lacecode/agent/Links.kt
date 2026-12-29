package io.github.theaeltra.lacecode.agent

import io.github.theaeltra.lacecode.terminal.TerminalLink
import java.net.URI

private val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*:(?!\\d)")
private val ANCHOR = Regex("#L(\\d{1,9})(?:C(\\d{1,9}))?(?:-L?\\d+(?:C\\d+)?)?$")
private val PLACE = Regex(":(\\d{1,9})(?::(\\d{1,9}))?(?:-\\d+)?$")

/** Where a link in the text of an agent leads: a web address or a file. Null for everything else. */
internal fun linkTarget(address: String): TerminalLink? {
    val url = address.trim()
    if (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
        return TerminalLink.Url(url)
    }
    var path = url
    val place = ANCHOR.find(path) ?: PLACE.find(path)
    if (place != null) path = path.substring(0, place.range.first)
    if (path.startsWith("file:", ignoreCase = true)) {
        path = runCatching { URI(path).path }.getOrNull() ?: return null
    } else if (SCHEME.containsMatchIn(path)) {
        return null
    }
    path = path.substringBefore('#')
    if (path.isEmpty()) return null
    val numbers = place?.groupValues.orEmpty()
    return TerminalLink.File(path, numbers.number(1), numbers.number(2))
}

private fun List<String>.number(index: Int) = getOrNull(index)?.toIntOrNull() ?: 0
