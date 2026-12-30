package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.agent.Choice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSheetTest {
    private val models = List(6) { Choice("claude/m$it", "Model $it", "Claude") } +
        List(6) { Choice("openai/g$it", "Gpt $it", "OpenAI") }

    @Test
    fun recentModelsComeFirst() {
        val groups = modelGroups(models, listOf("openai/g2", "gone/x", "claude/m1"), "")
        assertEquals(listOf(null, "Claude", "OpenAI"), groups.map { it.name })
        assertTrue(groups.first().isRecent)
        assertEquals(listOf("openai/g2", "claude/m1"), groups.first().choices.map { it.value })
        assertEquals(12, groups.drop(1).sumOf { it.choices.size })
        assertEquals(listOf("Claude", "OpenAI"), modelGroups(models, listOf("gone/x"), "").map { it.name })
    }

    @Test
    fun aShortListNeedsNoRecentOnes() {
        assertEquals(1, modelGroups(models.take(6), listOf("claude/m1"), "").size)
    }

    @Test
    fun everyWordHasToMatch() {
        val group = modelGroups(models, listOf("claude/m1"), "OPENAI  3").single()
        assertEquals(listOf("openai/g3"), group.choices.map { it.value })
        assertTrue(modelGroups(models, emptyList(), "claude gpt").isEmpty())
    }
}
