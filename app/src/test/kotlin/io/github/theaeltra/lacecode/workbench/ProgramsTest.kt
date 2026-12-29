package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostPlugins
import io.github.theaeltra.lacecode.host.PluginEntry
import io.github.theaeltra.lacecode.host.PluginList
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Installs every package as `night.owl`. */
internal class FakePlugins : HostPlugins {
    var failure: HostException? = null
    var installed = emptyList<PluginEntry>()
    val received = mutableListOf<Int>()

    fun entry(id: String, folder: String = "/x/$id", isLinked: Boolean = false): PluginEntry {
        val (publisher, name) = id.split('.')
        val manifest = """{"publisher": "$publisher", "name": "$name", "version": "1.0.0", "main": "./main.js"}"""
        return PluginEntry(id, "1.0.0", HostPath(folder), isLinked, manifest, null)
    }

    private fun add(entry: PluginEntry): PluginEntry {
        failure?.let { throw it }
        installed = installed.filter { it.id != entry.id } + entry
        return entry
    }

    override suspend fun list(): PluginList {
        failure?.let { throw it }
        return PluginList(installed, HostPath("/x/main.mjs"), HostPath("/x/storage"))
    }

    override suspend fun install(open: () -> InputStream): PluginEntry {
        received += open().use { it.readBytes().size }
        return add(entry("night.owl"))
    }

    override suspend fun link(path: HostPath) = add(entry("me.own", path.text, isLinked = true))

    override suspend fun clone(url: String, onProgress: (String) -> Unit): PluginEntry {
        onProgress("Receiving")
        return add(entry("git.one"))
    }

    override suspend fun remove(id: String) {
        failure?.let { throw it }
        installed = installed.filter { it.id != id }
    }
}

class ProgramsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val host = FakePlugins()
    private val notices = Notices()
    private val saved = mutableListOf<Set<String>>()
    private var changes = 0

    private fun run(test: suspend (Programs) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            test(Programs(scope, host, notices, saved::add) { changes++ })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aProgramRunsOnlyWhenItIsTurnedOn() = run { programs ->
        host.installed = listOf(host.entry("night.owl"), host.entry("day.lark"))
        programs.start(emptySet())
        programs.onConnected()
        until { programs.installed.size == 2 }
        assertNull(programs.running)

        programs.turnOn("night.owl")
        assertEquals(listOf(HostPath("/x/night.owl")), programs.running?.folders)
        assertEquals(listOf(setOf("night.owl")), saved)
        val before = changes
        programs.turnOn("night.owl")
        assertEquals("nothing changed", before, changes)
        programs.turnOff("night.owl")
        assertNull(programs.running)
    }

    @Test
    fun installingAsksForNothingAndRunsNothing() = run { programs ->
        val file = File(folder.root, "a.vsix").apply { writeText("12345") }
        val program = programs.install(file)
        assertEquals("night.owl", program?.id)
        assertEquals(listOf(5), host.received)
        assertNull(programs.running)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun anOwnFolderAndACloneAreOffered() = run { programs ->
        programs.link(HostPath("/home/own"))
        until { programs.asking?.id == "me.own" }
        programs.asking = null
        programs.clone("https://example.com/one")
        until { programs.asking?.id == "git.one" && programs.progress == null }
        assertNull(programs.running)
    }

    @Test
    fun aRemovedProgramIsTurnedOffEvenWhenDeletingFails() = run { programs ->
        host.installed = listOf(host.entry("night.owl"))
        programs.start(setOf("night.owl"))
        programs.onConnected()
        until { programs.running != null }

        host.failure = HostException("disconnected", "gone")
        assertTrue(!programs.remove("night.owl"))
        assertNull(programs.running)
        assertEquals(R.string.could_not_remove, notices.current?.message?.id)

        host.failure = null
        assertTrue(programs.remove("night.owl"))
        assertTrue(programs.installed.isEmpty())
    }

    @Test
    fun aBrokenExtensionIsNamed() = run { programs ->
        host.failure = HostException("bad_extension", "it has no program")
        programs.link(HostPath("/home/own"))
        until { notices.current != null }
        assertEquals(R.string.could_not_add_program, notices.current?.message?.id)
        assertNull(programs.asking)
    }
}
