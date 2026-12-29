package io.github.theaeltra.lacecode.agent

import io.github.theaeltra.lacecode.host.HostPath

/** Why a request deserves a second look. */
internal enum class Warning { Outside, GitSettings, ShellStartup, AgentSettings, TermuxSettings }

/**
 * What stands out in a request that touches [paths] or runs [command] in [root]. This only helps the
 * user to notice something. A command can do more than its text shows, so an empty answer does not
 * mean that it is safe.
 */
internal fun warnings(paths: List<String>, command: String?, root: HostPath, home: HostPath?): Set<Warning> {
    val found = sortedSetOf<Warning>()
    val words = command.orEmpty().split(WORD_ENDS).filter { word ->
        word.startsWith("/") || word.startsWith("~") || word.startsWith("\$HOME") || word.startsWith("\${HOME}") ||
            ".." in word || SETTINGS.any { (name) -> name.dropLast(1) in word }
    }
    for (path in paths + words) {
        val full = absolute(path, root, home)
        if (full.startsWith("/dev/")) continue
        if (full != root.text && !full.startsWith(root.text.trimEnd('/') + "/")) found += Warning.Outside
        for ((name, warning) in SETTINGS) {
            if ("$full/".contains("/$name")) found += warning
        }
    }
    return found
}

/** [path] without `.` and `..`, seen from [root]. Links are not followed. */
internal fun absolute(path: String, root: HostPath, home: HostPath?): String {
    val base = when {
        home == null -> path
        path == "~" || path.startsWith("~/") -> home.text + path.drop(1)
        path == "\$HOME" || path.startsWith("\$HOME/") -> home.text + path.removePrefix("\$HOME")
        path == "\${HOME}" || path.startsWith("\${HOME}/") -> home.text + path.removePrefix("\${HOME}")
        else -> path
    }
    val parts = ArrayList<String>()
    for (part in (if (base.startsWith("/")) base else "${root.text}/$base").split('/')) {
        when (part) {
            "", "." -> Unit
            ".." -> parts.removeLastOrNull()
            else -> parts += part
        }
    }
    return parts.joinToString("/", prefix = "/")
}

private val WORD_ENDS = Regex("[\\s\"'`;|&<>()=,]+")

private val SETTINGS = listOf(
    ".git/hooks/" to Warning.GitSettings,
    ".git/config/" to Warning.GitSettings,
    ".gitconfig/" to Warning.GitSettings,
    ".config/git/" to Warning.GitSettings,
    ".bashrc/" to Warning.ShellStartup,
    ".bash_profile/" to Warning.ShellStartup,
    ".profile/" to Warning.ShellStartup,
    ".zshrc/" to Warning.ShellStartup,
    ".zshenv/" to Warning.ShellStartup,
    ".zprofile/" to Warning.ShellStartup,
    ".config/fish/" to Warning.ShellStartup,
    ".opencode/" to Warning.AgentSettings,
    "opencode.json/" to Warning.AgentSettings,
    "opencode.jsonc/" to Warning.AgentSettings,
    ".config/opencode/" to Warning.AgentSettings,
    ".claude/" to Warning.AgentSettings,
    ".mcp.json/" to Warning.AgentSettings,
    ".codex/" to Warning.AgentSettings,
    ".gemini/" to Warning.AgentSettings,
    ".termux/" to Warning.TermuxSettings,
)
