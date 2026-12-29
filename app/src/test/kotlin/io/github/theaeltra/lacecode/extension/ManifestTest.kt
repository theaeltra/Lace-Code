package io.github.theaeltra.lacecode.extension

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ManifestTest {
    @Test
    fun textsComeFromTheirOwnFile() {
        val text = """{"publisher": "a", "name": "b", "version": "1.0.0", "displayName": "%title%",
            "contributes": {"themes": [{"label": "%dark%", "path": "a.json"}]}}"""
        val manifest = readManifest(text, """{"title": "Title", "dark": {"message": "Dark"}}""")
        assertEquals("Title", manifest.title)
        assertEquals("Dark", manifest.themes.single().label)
    }

    @Test
    fun whatWorksIsSaid() {
        assertEquals(Support.Works, readManifest(manifest(), null).support)
        assertEquals(Support.Program, readManifest(manifest(more = """, "main": "a.js""""), null).support)
        assertEquals(Support.None, readManifest(manifest(contributes = "{}"), null).support)
    }

    @Test
    fun namesThatCouldBePathsAreRefused() {
        for (name in listOf("..", "a/b", "", ".hidden", "a..b")) {
            assertFalse(name, isExtensionName(name))
        }
        val text = manifest(version = "../1")
        assertEquals(Flaw.Broken, assertThrows(ExtensionProblem::class.java) { readManifest(text, null) }.flaw)
    }

    @Test
    fun versionsAreCompared() {
        assertTrue(isNewer("1.10.0", "1.9.3"))
        assertTrue(isNewer("2.0.0", "2.0.0-beta"))
        assertTrue(isNewer("1.0.1", "1.0"))
        assertFalse(isNewer("1.0.0", "1.0.0"))
        assertFalse(isNewer("1.0.0", "1.0.0+5"))
        assertFalse(isNewer("1.0.0", "1.2.0"))
    }

    @Test
    fun theRegistryAnswerIsRead() {
        val found = offers(
            """{"totalSize": 40, "extensions": [
                {"namespace": "Night", "name": "owl", "version": "1.0.0", "displayName": "Night Owl",
                 "description": "Dark", "downloadCount": 1200, "verified": true},
                {"namespace": "../x", "name": "owl"}]}""",
        )
        assertEquals(40, found.total)
        val offer = found.list.single()
        assertEquals("night.owl", offer.id)
        assertEquals(1200, offer.downloads)

        val answer = """{"namespace": "Night", "name": "owl", "version": "1.0.0", "license": "MIT",
            "files": {"download": "https://a/d", "sha256": "https://a/s", "manifest": "https://a/m"}}"""
        val details = offerDetails(answer) { if (it == "https://a/s") "AB".repeat(32) else manifest() }
        assertEquals("ab".repeat(32), details.checksum)
        assertEquals(1, details.manifest.themes.size)

        val unchecked = assertThrows(ExtensionProblem::class.java) { offerDetails(answer) { "" } }
        assertEquals(Flaw.WrongChecksum, unchecked.flaw)
        val nonsense = assertThrows(ExtensionProblem::class.java) { offers("<html>") }
        assertEquals(Flaw.Unreachable, nonsense.flaw)
    }

    @Test
    fun iconsAloneAreEnough() {
        val icons = readManifest(manifest(contributes = ICONS), null)
        assertEquals(Support.Works, icons.support)
        assertEquals(listOf(IconPart("owl-icons", "Owl Icons", "./icons/owl.json")), icons.iconThemes)
    }
}
