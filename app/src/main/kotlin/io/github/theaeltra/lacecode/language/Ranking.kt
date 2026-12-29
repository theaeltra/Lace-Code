package io.github.theaeltra.lacecode.language

private const val MAX_SHOWN = 100

/** The items that fit what was typed for them, the best first. */
internal fun ranked(items: List<Suggestion>, typed: (Suggestion) -> String): List<Suggestion> = items
    .mapNotNull { item -> fit(typed(item), item.filter)?.let { it to item } }
    .sortedWith(compareByDescending<Pair<Int, Suggestion>> { it.first }.thenBy { it.second.order })
    .take(MAX_SHOWN)
    .map { it.second }

/** How well [name] fits [typed]. Null when its letters are not in [name] in this order. */
internal fun fit(typed: String, name: String): Int? {
    if (typed.isEmpty()) return 0
    if (name.startsWith(typed)) return 4
    if (name.startsWith(typed, ignoreCase = true)) return 3
    var at = 0
    var isAtStarts = true
    for (letter in typed) {
        var next = name.indexOf(letter, at, ignoreCase = true)
        if (next < 0) return null
        if (next != at || at == 0) {
            // A letter that begins a part of the name counts more than the same one inside of it.
            val start = (next until name.length).firstOrNull { name[it].equals(letter, ignoreCase = true) && begins(name, it) }
            if (start != null) next = start else isAtStarts = false
        }
        at = next + 1
    }
    if (isAtStarts) return 2
    return if (name.contains(typed, ignoreCase = true)) 1 else 0
}

private fun begins(name: String, index: Int): Boolean {
    if (index == 0) return true
    val before = name[index - 1]
    return !before.isLetterOrDigit() || (name[index].isUpperCase() && !before.isUpperCase())
}
