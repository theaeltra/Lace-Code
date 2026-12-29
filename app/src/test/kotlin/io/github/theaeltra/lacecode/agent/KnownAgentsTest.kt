package io.github.theaeltra.lacecode.agent

import io.github.theaeltra.lacecode.workbench.DEFAULT_AGENT
import io.github.theaeltra.lacecode.workbench.DEFAULT_PANEL_AGENT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KnownAgentsTest {
    @Test
    fun theFirstOneIsTheUsualOne() {
        assertEquals(DEFAULT_PANEL_AGENT, KNOWN_AGENTS.first().command)
        assertEquals(DEFAULT_AGENT, KNOWN_AGENTS.first().terminal)
    }

    @Test
    fun aProgramIsKnownWithOtherArgumentsToo() {
        assertEquals("Gemini CLI", knownAgent(listOf("gemini", "--acp", "--model", "x"))?.name)
        assertEquals("OpenCode", knownAgent(listOf("/usr/bin/opencode", "acp"))?.name)
        assertNull(knownAgent(listOf("other", "acp")))
        assertNull(knownAgent(emptyList()))
    }
}
