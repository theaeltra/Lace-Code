package io.github.theaeltra.lacecode.language

import org.json.JSONObject

/** A language server that Lace starts by itself when it is installed. */
internal class KnownServer(
    val name: String,
    val command: List<String>,
    /** VS Code language ids. */
    val languages: Set<String>,
    /** Installs it in Termux. */
    val install: String,
    /** The `initializationOptions`, as JSON. */
    private val options: String? = null,
    /** Older TypeScript programs that other servers bring along, below the folder of the global Node packages. */
    val spares: List<String> = emptyList(),
    val id: String = command.first(),
) {
    fun options(): JSONObject? = options?.let(::JSONObject)
}

private const val NODE = "pkg install -y nodejs && npm install -g"

internal val KNOWN_SERVERS = listOf(
    KnownServer(
        name = "TypeScript",
        command = listOf("typescript-language-server", "--stdio"),
        languages = setOf("javascript", "javascriptreact", "typescript", "typescriptreact"),
        // Version 7 has no program for Android, and the server needs an older one.
        install = "$NODE typescript@6 typescript-language-server",
        spares = listOf("vscode-langservers-extracted", "typescript-language-server")
            .map { "$it/node_modules/typescript/lib/tsserver.js" },
    ),
    KnownServer(
        name = "clangd",
        command = listOf("clangd"),
        languages = setOf("c", "cpp"),
        install = "pkg install -y clang",
    ),
    KnownServer(
        name = "rust-analyzer",
        command = listOf("rust-analyzer"),
        languages = setOf("rust"),
        install = "pkg install -y rust-analyzer",
    ),
    KnownServer(
        name = "Pyright",
        command = listOf("pyright-langserver", "--stdio"),
        languages = setOf("python"),
        install = "$NODE pyright",
    ),
    KnownServer(
        name = "JSON",
        command = listOf("vscode-json-language-server", "--stdio"),
        languages = setOf("json", "jsonc"),
        install = "$NODE vscode-langservers-extracted",
        options = """{"provideFormatter": true}""",
    ),
    KnownServer(
        name = "HTML",
        command = listOf("vscode-html-language-server", "--stdio"),
        languages = setOf("html"),
        install = "$NODE vscode-langservers-extracted",
        options = """{"provideFormatter": true}""",
    ),
    KnownServer(
        name = "CSS",
        command = listOf("vscode-css-language-server", "--stdio"),
        languages = setOf("css", "scss", "less"),
        install = "$NODE vscode-langservers-extracted",
        options = """{"provideFormatter": true}""",
    ),
)

internal fun knownServer(language: String?) = KNOWN_SERVERS.firstOrNull { language in it.languages }
