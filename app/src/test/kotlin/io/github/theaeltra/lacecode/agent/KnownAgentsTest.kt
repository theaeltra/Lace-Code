package io.github.theaeltra.lacecode.agent

import io.github.theaeltra.lacecode.workbench.DEFAULT_AGENT
import io.github.theaeltra.lacecode.workbench.DEFAULT_PANEL_AGENT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KnownAgentsTest {
    @Test
    fun theUsualOneIsKnown() {
        val usual = KNOWN_AGENTS.single { it.command == DEFAULT_PANEL_AGENT }
        assertEquals("Lace", usual.name)
        assertEquals(usual, knownAgent(listOf(BUILT_IN_AGENT)))
        assertEquals("OpenCode", KNOWN_AGENTS.single { it.terminal == DEFAULT_AGENT }.name)
    }

    @Test
    fun aProgramIsKnownWithOtherArgumentsToo() {
        assertEquals("Gemini CLI", knownAgent(listOf("gemini", "--acp", "--model", "x"))?.name)
        assertEquals("OpenCode", knownAgent(listOf("/usr/bin/opencode", "acp"))?.name)
        assertNull(knownAgent(listOf("other", "acp")))
        assertNull(knownAgent(emptyList()))
    }
}
