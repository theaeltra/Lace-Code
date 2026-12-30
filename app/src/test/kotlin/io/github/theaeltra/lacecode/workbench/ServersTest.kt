package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.host.HostPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ServersTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun theServerUsedLastComesFirst() {
        val list = ServerList().opened("a").opened("b").opened("a")
        assertEquals(ServerList(listOf("a", "b"), "a"), list)
        assertEquals(ServerList(listOf("a", "b")), list.closed())
        assertEquals(ServerList(listOf("a"), "a"), list.without("b"))
    }

    @Test
    fun onlySomeServersAreRemembered() {
        val list = (1..30).fold(ServerList()) { all, number -> all.opened("$number") }
        assertEquals(20, list.recent.size)
        assertEquals("30", list.recent.first())
    }

    @Test
    fun remembersTheServers() {
        val storage = ServerStorage(folder.root)
        assertEquals(ServerList(), storage.load())
        val list = ServerList().opened("me@example.org:22").opened("work")
        storage.save(list)
        assertEquals(list, ServerStorage(folder.root).load())
        storage.save(list.closed())
        assertEquals(list.closed(), ServerStorage(folder.root).load())
    }

    @Test
    fun startsOnThePhoneWhenTheListIsDamaged() {
        folder.newFile("servers.json").writeText("{\"recent\": [")
        assertEquals(ServerList(), ServerStorage(folder.root).load())
    }

    @Test
    fun everyMachineHasItsOwnProjects() {
        val storage = ServerStorage(folder.root)
        assertNotEquals(storage.folderOf("a"), storage.folderOf("b"))
        assertEquals(storage.folderOf("a"), storage.folderOf("a"))
        val onServer = AppStorage(storage.folderOf("../a"))
        onServer.save(AppState().opened(HostPath("/home/a")))
        assertEquals(AppState(), AppStorage(folder.root).load())
        assertEquals(AppState(), AppStorage(storage.folderOf("b")).load())
        assertEquals(listOf(HostPath("/home/a")), AppStorage(storage.folderOf("../a")).load().recents)
    }
}
