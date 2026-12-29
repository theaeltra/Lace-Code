package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.extension.Support
import io.github.theaeltra.lacecode.extension.readManifest
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class NewExtensionTest {
    @Test
    fun namesAreMadeOfPlainLetters() {
        assertEquals("my-notes", extensionName("My Notes"))
        assertEquals("a-b2", extensionName("..A \"b2\"!"))
        assertEquals("my-extension", extensionName("日本"))
    }

    @Test
    fun theExampleBecomesAnExtensionWithAProgram() {
        val files = extensionFiles("My Notes") { File("src/main/assets/extension", it).readText() }.toMap()
        val manifest = readManifest(files.getValue("package.json"), null)
        assertEquals("local.my-notes", manifest.id)
        assertEquals("My Notes", manifest.title)
        assertEquals(Support.Program, manifest.support)
        assertFalse(files.values.any { "__NAME__" in it || "__TITLE__" in it })
    }
}
