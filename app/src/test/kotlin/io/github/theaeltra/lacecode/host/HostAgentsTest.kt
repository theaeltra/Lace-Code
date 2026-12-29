package io.github.theaeltra.lacecode.host

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class HostAgentsTest {
    @Test
    fun readsTheListOfSessions() {
        val answer = JSONObject(
            """{"sessions": [
                {"id": "a", "folder": "/p", "command": ["opencode", "acp"], "title": "Fix it",
                 "state": "ready", "running": true, "waiting": 1, "created": 5, "updated": 7},
                {"id": "b", "folder": {"raw": "2fff"}, "command": [], "title": null, "state": "stopped"}
            ]}""",
        )
        val first = AgentEntry("a", HostPath("/p"), listOf("opencode", "acp"), "Fix it", "ready", true, 1, 7)
        val second = AgentEntry("b", HostPath("/\uDCFF"), emptyList(), null, "stopped", false, 0, 0)
        assertEquals(listOf(first, second), agentEntries(answer))
        assertEquals(emptyList<AgentEntry>(), agentEntries(JSONObject()))
    }

    @Test
    fun revertedFilesHaveTheirPlaceAndTrashId() {
        val answer = JSONObject(
            """{"reverted": [{"path": "a/b", "id": "7"}, {"path": "c"}],
            "failed": [{"path": "d", "error": {"code": "conflict", "message": "changed"}}]}""",
        )
        val reverted = reverted(HostPath("/p"), answer)
        assertEquals(listOf(Discarded(HostPath("/p/a/b"), "7"), Discarded(HostPath("/p/c"), null)), reverted.files)
        assertEquals("conflict", reverted.failed.single().code)
    }
}
