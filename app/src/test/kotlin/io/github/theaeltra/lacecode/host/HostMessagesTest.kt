package io.github.theaeltra.lacecode.host

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostMessagesTest {
    @Test
    fun readsEvents() {
        assertEquals(
            HostEvent.Connected(installedMs = 120, connectedMs = 340),
            HostMessages.event("""{"type":"connected","installed_ms":120,"connected_ms":340}"""),
        )
        assertEquals(
            HostEvent.Connected(installedMs = null, connectedMs = 90),
            HostMessages.event("""{"type":"connected","connected_ms":90}"""),
        )
        assertEquals(
            HostEvent.Error(4, "not_found", "gone"),
            HostMessages.event("""{"type":"error","id":4,"error":{"code":"not_found","message":"gone"}}"""),
        )
        assertEquals(HostEvent.Closed, HostMessages.event("""{"type":"closed"}"""))
    }

    @Test
    fun anAnswerWithoutContentIsAnEmptyObject() {
        val event = HostMessages.event("""{"type":"result","id":2,"value":null}""") as HostEvent.Result
        assertEquals(0, event.value.length())
    }

    @Test
    fun readsNamesThatAreNotText() {
        val listing = HostMessages.listing(
            JSONObject(
                """{"path":"/home","truncated":false,"entries":[
                    {"name":"src","kind":"folder","size":0,"modified":0},
                    {"name":{"raw":"61ff"},"kind":"file","size":1,"modified":0}]}""",
            ),
        )
        assertEquals(HostPath("/home"), listing.path)
        assertEquals(FolderEntry("src", isFolder = true), listing.entries[0])
        assertEquals("a\uDCFF", listing.entries[1].name)
    }

    @Test
    fun readsWhatTheHostReports() {
        val event = HostMessages.event(
            """{"type":"host","event":"watch.changed","data":{"paths":["/a/b",{"raw":"2fff"}],"rescan":false}}""",
        ) as HostEvent.Host
        assertEquals("watch.changed", event.name)
        assertEquals(
            Changes(listOf(HostPath("/a/b"), HostPath("/\uDCFF")), rescan = false),
            HostMessages.changes(event.data),
        )
    }

    @Test
    fun readsAnOutdatedHost() {
        val json = """{"version":"dev-2","pid":10,"home":"/home"}"""
        assertNull(HostMessages.info(JSONObject(json)).outdated)
        val busy = JSONObject(json).put(
            "outdated",
            JSONObject("""{"protocol":1,"version":"dev-1","pid":9,"terminals":2,"agents":0}"""),
        )
        assertEquals(OutdatedHost("dev-1", terminals = 2, agents = 0), HostMessages.info(busy).outdated)
    }

    @Test
    fun knowsWhichTermuxIsTooOld() {
        assertTrue(Termux.isTooOld("0.101"))
        assertFalse(Termux.isTooOld("0.109"))
        assertFalse(Termux.isTooOld("0.118.3"))
        assertFalse(Termux.isTooOld("googleplay.2025.10.05"))
    }
}
