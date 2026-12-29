package io.github.theaeltra.lacecode.agent

/** An agent that was seen to work in Termux. Others can be entered by their command. */
internal data class KnownAgent(
    val name: String,
    /** What the panel starts. */
    val command: String,
    /** Its own interface in a terminal. */
    val terminal: String,
    val install: String,
    val signIn: String,
)

internal val KNOWN_AGENTS = listOf(
    KnownAgent(
        name = "OpenCode",
        command = "opencode acp",
        terminal = "opencode",
        install = "pkg install opencode",
        signIn = "opencode auth login",
    ),
    KnownAgent(
        name = "Gemini CLI",
        command = "gemini --acp",
        terminal = "gemini",
        // The native parts that it would build are optional, and building them fails in Termux.
        install = "pkg install nodejs && npm install -g --ignore-scripts @google/gemini-cli",
        signIn = "gemini",
    ),
)

/** What is known about the program of a session, whatever its arguments are. */
internal fun knownAgent(command: List<String>): KnownAgent? =
    KNOWN_AGENTS.firstOrNull { it.command.substringBefore(' ') == command.firstOrNull()?.substringAfterLast('/') }
