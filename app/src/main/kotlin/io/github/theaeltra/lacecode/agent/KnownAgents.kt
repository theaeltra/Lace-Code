package io.github.theaeltra.lacecode.agent

/** Lace's own agent. The host runs itself for this command. */
internal const val BUILT_IN_AGENT = "lace"

/** An agent that was seen to work in Termux. Others can be entered by their command. */
internal data class KnownAgent(
    val name: String,
    /** What the panel starts. */
    val command: String,
    /** Its own interface in a terminal, when it has one. */
    val terminal: String? = null,
    val install: String? = null,
    val signIn: String? = null,
)

internal val KNOWN_AGENTS = listOf(
    KnownAgent(name = "Lace", command = BUILT_IN_AGENT),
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
