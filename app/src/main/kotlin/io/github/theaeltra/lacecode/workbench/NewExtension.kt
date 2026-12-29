package io.github.theaeltra.lacecode.workbench

/** The files of the example in the assets that a new extension begins with. */
private val EXAMPLE = listOf("package.json", "main.js", "README.md", "AGENTS.md", "GUIDE.md")

/** The name of an extension in a folder called [folder], with nothing in it that needs quotes anywhere. */
internal fun extensionName(folder: String): String =
    folder.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(60).trimEnd('-').ifEmpty { "my-extension" }

/** Name and text of each file. [read] gives a file of the example. */
internal fun extensionFiles(folder: String, read: (String) -> String): List<Pair<String, String>> {
    val name = extensionName(folder)
    val title = name.split('-').joinToString(" ") { it.replaceFirstChar(Char::uppercaseChar) }
    return EXAMPLE.map { file -> file to read(file).replace("__NAME__", name).replace("__TITLE__", title) }
}
