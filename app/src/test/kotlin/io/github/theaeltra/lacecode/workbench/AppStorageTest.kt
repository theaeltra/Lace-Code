package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.editor.ScrollPlace
import io.github.theaeltra.lacecode.host.FileVersion
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.settings.Settings
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppStorageTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val root = HostPath("/home/a\uDCFF")

    @Test
    fun remembersTheState() {
        val storage = AppStorage(folder.root)
        assertEquals(AppState(), storage.load())
        val state = AppState(
            home = HostPath("/home"),
            askedToNotify = true,
            accepted = setOf(root),
            trusted = setOf(root),
            restricted = setOf(HostPath("/other")),
            programs = setOf("a.b"),
            models = listOf("claude/x", "openai/y"),
            hasSkills = false,
            skillsOff = setOf("how"),
        )
            .opened(root).opened(HostPath("/home/b"))
        storage.save(state)
        assertEquals(state, AppStorage(folder.root).load())
        assertEquals(listOf(HostPath("/home/b"), root), state.recents)
        assertEquals(listOf(root, HostPath("/home/b")), state.opened(root).recents)
    }

    @Test
    fun settingsOfOlderVersionsAreFoundOnce() {
        folder.newFile("state.json").writeText(
            """{"wrap": false, "showsKeyRow": true, "agent": "claude", "theme": "a", "followsSystem": true}""",
        )
        val storage = AppStorage(folder.root)
        val expected = setOf(
            Settings.WordWrap to "off",
            Settings.TerminalAgent to "claude",
            Settings.ColorTheme to "a",
            Settings.FollowsSystem to true,
        )
        assertEquals(expected, storage.oldSettings().toSet<Any>())
        storage.save(storage.load())
        assertEquals(emptyList<Any>(), storage.oldSettings())
    }

    @Test
    fun startsFreshWhenTheStateIsDamaged() {
        folder.newFile("state.json").writeText("{\"recents\": [")
        assertEquals(AppState(), AppStorage(folder.root).load())
    }

    @Test
    fun remembersTheTabsOfEachProject() {
        val storage = AppStorage(folder.root)
        val session = Session(
            files = listOf(
                SavedFile("1", root.child("x"), preview = true),
                SavedFile("2", root.child("y"), anchor = 3, head = 9, place = ScrollPlace(4, 5, 6)),
            ),
            active = "2",
            expanded = setOf(root.child("src")),
            recent = listOf(root.child("y"), root.child("z")),
        )
        storage.project(root).save(session)
        assertEquals(session, storage.project(root).session())
        assertEquals(Session(), storage.project(HostPath("/home/a")).session())
    }

    @Test
    fun remembersTheSavedCommands() {
        val project = AppStorage(folder.root).project(root)
        assertEquals(SavedCommands(), project.commands())
        val saved = SavedCommands(listOf(SavedCommand("a \"b\"", "echo 'ü'")), LastTask("x", isSaved = false))
        project.saveCommands(saved)
        assertEquals(saved, project.commands())
        project.saveCommands(SavedCommands())
        assertEquals(SavedCommands(), project.commands())
    }

    @Test
    fun keepsBackupsExactly() {
        val project = AppStorage(folder.root).project(root)
        val content = "{\"a\": 1}\n\r\nü".toByteArray() + byteArrayOf(0, -1)
        project.saveBackup("1", Backup(root.child("x"), FileVersion(5, "ab"), content))
        project.saveBackup("2", Backup(root.child("y"), null, ByteArray(0)))
        assertEquals(setOf("1", "2"), project.backups())

        val backup = project.backup("1")!!
        assertEquals(root.child("x"), backup.path)
        assertEquals(FileVersion(5, "ab"), backup.version)
        assertArrayEquals(content, backup.content)
        assertNull(project.backup("2")!!.version)

        project.deleteBackup("1")
        assertEquals(setOf("2"), project.backups())
        assertNull(project.backup("1"))
    }
}
