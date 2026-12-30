package io.github.theaeltra.lacecode.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class ActivityTest {
    private val message = UserMessage(1, "Fix it", emptyList())
    private val thought = AgentText(2, null, "Hm", isThought = true)
    private val answer = AgentText(3, null, "I will", isThought = false)

    private fun tool(kind: ToolKind, status: ToolStatus) = ToolCall(4, "t", kind = kind, status = status)

    @Test
    fun textSaysWhetherTheAgentThinksOrWrites() {
        assertEquals(Activity.Thinking, activityOf(emptyList()))
        assertEquals(Activity.Thinking, activityOf(listOf(message)))
        assertEquals(Activity.Thinking, activityOf(listOf(message, thought)))
        assertEquals(Activity.Writing, activityOf(listOf(message, thought, answer)))
    }

    @Test
    fun aRunningToolSaysMore() {
        val running = tool(ToolKind.Execute, ToolStatus.Running)
        assertEquals(Activity.Running, activityOf(listOf(message, running, answer)))
        assertEquals(Activity.Reading, activityOf(listOf(message, tool(ToolKind.Read, ToolStatus.Running))))
        assertEquals(Activity.Thinking, activityOf(listOf(message, tool(ToolKind.Execute, ToolStatus.Done))))
    }

    @Test
    fun onlyThePresentTurnCounts() {
        assertEquals(Activity.Thinking, activityOf(listOf(tool(ToolKind.Edit, ToolStatus.Running), answer, message)))
    }
}
