package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.agent.AgentItem
import io.github.theaeltra.lacecode.agent.ToolCall
import io.github.theaeltra.lacecode.agent.ToolKind
import io.github.theaeltra.lacecode.agent.ToolStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentRowsTest {
    private fun tool(key: Long, kind: ToolKind, status: ToolStatus = ToolStatus.Done): AgentItem =
        ToolCall(key, "t$key", "", kind, status, emptyList(), emptyList(), null)

    private fun keys(vararg items: AgentItem) = AgentRows().of(items.toList()).map { it.key }

    @Test
    fun finishedReadingSharesARow() {
        val rows = AgentRows().of(
            listOf(
                tool(1, ToolKind.Read),
                tool(2, ToolKind.Search),
                tool(3, ToolKind.Edit),
                tool(4, ToolKind.Read),
            ),
        )
        assertEquals(3, rows.size)
        assertEquals(listOf(1L, 2L), (rows[0] as AgentRow.Group).tools.map { it.key })
        assertEquals(4L, ((rows[2] as AgentRow.Entry).item as ToolCall).key)
    }

    @Test
    fun whatRunsOrFailedStaysVisible() {
        val failed = tool(2, ToolKind.Read, ToolStatus.Failed)
        val running = tool(4, ToolKind.Read, ToolStatus.Running)
        assertEquals(4, keys(tool(1, ToolKind.Read), failed, tool(3, ToolKind.Read), running).size)
    }
}
