package io.github.theaeltra.lacecode.workbench

/** `java.net.URI` refuses addresses that browsers take, so the start is matched instead. */
private val LOCAL = Regex(
    """https?://(localhost|127\.0\.0\.1)(:\d{1,5})?([/?#].*)?""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
)
private val SCHEME = Regex("""^[a-z][a-z0-9+.-]*://""", RegexOption.IGNORE_CASE)
private val ANY_HOST = Regex("""^(https?://)0\.0\.0\.0(?=[:/?#]|$)""", RegexOption.IGNORE_CASE)

/** Whether [address] is a page of a server on this phone. */
internal fun isLocal(address: String) = LOCAL.matches(address)

/** The address for what the user entered. A number alone is a port. */
internal fun addressOf(text: String): String {
    val entered = text.trim()
    val address = when {
        SCHEME.containsMatchIn(entered) -> entered
        entered.isNotEmpty() && entered.all { it in '0'..'9' } -> "http://localhost:$entered"
        else -> "http://$entered"
    }
    // Servers that listen everywhere print this one, but it is no place to go to.
    return ANY_HOST.replace(address, "$1localhost")
}
