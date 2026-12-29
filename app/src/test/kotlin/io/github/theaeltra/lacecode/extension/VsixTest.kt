package io.github.theaeltra.lacecode.extension

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VsixTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val file get() = File(folder.root, "test.vsix")
    private val store by lazy { ExtensionStore(File(folder.root, "extensions")) }

    private fun flaw(work: () -> Unit) = assertThrows(ExtensionProblem::class.java) { work() }.flaw

    private fun names() = File(folder.root, "extensions").list().orEmpty().sorted()

    @Test
    fun aThemeIsInstalledWithoutProgramsAndReadAgain() {
        archive(
            file,
            "extension/package.json" to manifest(),
            "extension/themes/owl.json" to THEME,
            "extension/dist/main.js" to "run()",
            "extension/node_modules/a/readme.md" to "a",
        )
        val installed = store.install(file)
        assertEquals("night.owl", installed.id)
        assertEquals(THEME, installed.text("themes/owl.json"))
        assertFalse(File(installed.folder, "dist/main.js").exists())
        assertFalse(File(installed.folder, "node_modules").exists())
        assertEquals(listOf("night.owl"), store.read().map { it.id })
    }

    @Test
    fun aNewVersionReplacesTheOldOne() {
        store.install(nightOwl(file))
        store.install(nightOwl(file, version = "1.1.0"))
        assertEquals(listOf("night.owl-1.1.0"), names())
        store.install(nightOwl(file, version = "1.1.0"))
        assertEquals(listOf("night.owl-1.1.0"), names())
        store.remove("night.owl")
        assertTrue(names().isEmpty())
    }

    @Test
    fun namesThatLeaveTheFolderAreRefused() {
        for (name in listOf("extension/../../evil", "/etc/evil", "extension/a\\..\\evil", "extension/./../../evil")) {
            archive(file, "extension/package.json" to manifest(), "extension/themes/owl.json" to THEME, name to "x")
            assertEquals(name, Flaw.Unsafe, flaw { store.install(file) })
        }
        assertTrue(names().isEmpty())
        assertFalse(File(folder.root, "evil").exists())
    }

    @Test
    fun theSameNameTwiceIsRefused() {
        archive(
            file,
            "extension/package.json" to manifest(),
            "extension/themes/owl.json" to THEME,
            "extension/THEMES/owl.json" to "other",
        )
        assertEquals(Flaw.Unsafe, flaw { store.install(file) })
    }

    @Test
    fun aFileThatGrowsWhenUnpackedIsRefused() {
        archive(
            file,
            "extension/package.json" to manifest(),
            "extension/themes/owl.json" to " ".repeat(21 * 1024 * 1024),
        )
        assertTrue("the archive itself is small", file.length() < 1024 * 1024)
        assertEquals(Flaw.TooLarge, flaw { store.install(file) })
        assertTrue(names().isEmpty())
    }

    @Test
    fun aFailedUpdateKeepsWhatIsThere() {
        store.install(nightOwl(file))
        assertEquals(Flaw.NothingUsable, flaw { store.install(nightOwl(file, version = "2.0.0", theme = "{")) })
        assertEquals(Flaw.Broken, flaw { store.install(nightOwl(file, version = "2.0.0"), expected = "other.name") })
        file.writeText("not an archive")
        assertEquals(Flaw.Broken, flaw { store.install(file) })
        assertEquals(listOf("1.0.0"), store.read().map { it.manifest.version })
    }

    @Test
    fun leftoversAreClearedAway() {
        store.install(nightOwl(file))
        File(folder.root, "extensions/.new-1/a").mkdirs()
        File(folder.root, "extensions/broken").mkdirs()
        assertEquals(1, store.read().size)
        assertFalse(".new-1" in names())
    }

    @Test
    fun aThemeOutsideTheExtensionIsNotRead() {
        val installed = store.install(nightOwl(file))
        assertEquals(Flaw.Unsafe, flaw { installed.text("../../test.vsix") })
    }
}
