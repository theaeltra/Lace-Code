package io.github.theaeltra.lacecode.extension

/** The files in `assets/snippets` for a VS Code language id, without their ending. */
internal fun builtInSnippetFiles(language: String): List<String> = when (language) {
    "javascriptreact" -> listOf("javascript", "react")
    "typescriptreact" -> listOf("typescript", "react")
    "vue", "svelte" -> listOf("html", "javascript")
    "scss", "less" -> listOf("css")
    "javascript", "typescript", "html", "css", "python", "kotlin", "rust", "java", "c", "cpp", "csharp", "go", "php",
    "shellscript", "ruby", "swift", "dart", "lua", "sql", "groovy", "markdown",
    -> listOf(language)
    else -> emptyList()
}

/** Reads what comes with Lace. The files are checked by a test. */
internal fun builtInSnippets(language: String, read: (name: String) -> String): List<Snippet> =
    builtInSnippetFiles(language).flatMap { readSnippets(read("snippets/$it.json")) }
