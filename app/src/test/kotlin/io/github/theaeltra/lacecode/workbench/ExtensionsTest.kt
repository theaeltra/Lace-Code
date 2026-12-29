package io.github.theaeltra.lacecode.workbench

import androidx.compose.ui.text.input.TextFieldValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.extension.Category
import io.github.theaeltra.lacecode.extension.ExtensionStore
import io.github.theaeltra.lacecode.extension.Offer
import io.github.theaeltra.lacecode.extension.OfferDetails
import io.github.theaeltra.lacecode.extension.Offers
import io.github.theaeltra.lacecode.extension.Registry
import io.github.theaeltra.lacecode.extension.manifest
import io.github.theaeltra.lacecode.extension.nightOwl
import io.github.theaeltra.lacecode.extension.owlIcons
import io.github.theaeltra.lacecode.extension.owlProgram
import io.github.theaeltra.lacecode.extension.owlWords
import io.github.theaeltra.lacecode.extension.readManifest
import java.io.File
import java.io.IOException
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private class FakeRegistry : Registry {
    @Volatile var version = "1.0.0"

    @Volatile var failure: IOException? = null

    /** A download that goes on until it is told to stop. */
    @Volatile var isEndless = false

    @Volatile var wasStopped = false

    @Volatile var hasOnlyIcons = false
    @Volatile var hasOnlyWords = false
    @Volatile var hasOnlyProgram = false
    val asked = CopyOnWriteArrayList<String>()

    fun offer(name: String = "owl") = Offer("Night", name, version, "Night Owl", "", 10, false, false)

    override fun search(query: String, category: Category, offset: Int): Offers {
        asked += "search $query $offset"
        failure?.let { throw it }
        return Offers(3, if (offset == 0) listOf(offer(), offer("bat")) else listOf(offer("bat"), offer("cat")))
    }

    override fun details(publisher: String, name: String): OfferDetails {
        asked += "details $publisher.$name"
        failure?.let { throw it }
        return OfferDetails(offer(name), "MIT", null, 100, readManifest(manifest(version), null), "", "")
    }

    override fun download(details: OfferDetails, file: File, onProgress: (Long) -> Boolean) {
        while (isEndless) {
            if (!onProgress(1)) {
                wasStopped = true
                throw IOException("stopped")
            }
            Thread.sleep(5)
        }
        when {
            hasOnlyIcons -> owlIcons(file, details.offer.version)
            hasOnlyWords -> owlWords(file)
            hasOnlyProgram -> owlProgram(file)
            else -> nightOwl(file, details.offer.version)
        }
        onProgress(file.length())
    }
}

class ExtensionsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val registry = FakeRegistry()
    private val languages = Languages(Dispatchers.IO) {}
    private val notices = Notices()
    private lateinit var themes: Themes
    private lateinit var iconThemes: IconThemes
    private lateinit var programs: Programs
    private val plugins = FakePlugins()

    private fun run(test: suspend (Extensions) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            themes = Themes(scope, Dispatchers.IO, notices, { throw IOException(it) }, isSystemDark = true) {}
            iconThemes = IconThemes(scope, Dispatchers.IO, notices) {}
            val store = ExtensionStore(File(folder.root, "extensions"))
            val cache = folder.newFolder()
            programs = Programs(scope, plugins, notices, {}) {}
            val extensions = Extensions(scope, Dispatchers.IO, store, registry, cache, notices, themes, iconThemes, languages, programs)
            extensions.start()
            test(extensions)
            until { extensions.installing == null }
            until { cache.list().orEmpty().isEmpty() }
        } finally {
            scope.cancel()
        }
    }

    private suspend fun Extensions.installOwl() {
        install(registry.offer())
        until { find("night.owl")?.manifest?.version == registry.version && installing == null }
    }

    @Test
    fun anInstalledThemeCanBeChosenAndIsGoneAfterRemoving() = run { extensions ->
        extensions.installOwl()
        assertTrue("the themes are offered at once", themes.isOpen)
        val id = "night.owl/Night Owl"
        assertTrue(themes.entries.any { it.id == id })
        themes.choose(id)
        until { themes.current.id == id }

        extensions.remove("night.owl")
        until { themes.current.id == "lace-dark" }
        assertEquals("lace-dark", themes.chosen)
        assertEquals(R.string.removed_extension, notices.current?.message?.id)
        assertTrue(themes.entries.none { it.id == id })
    }

    @Test
    fun iconsCanBeChosenAndAreGoneAfterRemoving() = run { extensions ->
        registry.hasOnlyIcons = true
        extensions.installOwl()
        assertTrue("the icons are offered at once", iconThemes.isOpen)
        assertTrue(!themes.isOpen)
        val id = "night.owl/owl-icons"
        assertEquals(listOf(id), iconThemes.entries.map { it.id })
        iconThemes.choose(id)
        until { iconThemes.current != null }

        extensions.remove("night.owl")
        until { iconThemes.current == null }
        assertNull(iconThemes.chosen)
        assertEquals(R.string.removed_extension, notices.current?.message?.id)
    }

    @Test
    fun snippetsAndLanguagesAreUsedUntilTheyAreRemoved() = run { extensions ->
        registry.hasOnlyWords = true
        extensions.installOwl()
        assertTrue("there is nothing to choose", !themes.isOpen && !iconThemes.isOpen)
        assertEquals("owlish", languages.languageOf("a.d.OWL"))
        assertEquals("owlish", languages.languageOf("nest"))
        assertEquals("rust", languages.languageOf("a.rs"))
        val parts = languages.parts("owlish")
        assertEquals(listOf("hoot"), parts.snippets.flatMap { it.prefixes })
        assertEquals(";;", parts.rules.line)
        assertTrue(languages.parts("rust").snippets.isEmpty())

        extensions.remove("night.owl")
        until { extensions.installed.isEmpty() }
        assertEquals(null, languages.languageOf("a.owl"))
        assertTrue(languages.parts("owlish").snippets.isEmpty())
    }

    @Test
    fun aProgramGoesToTermuxAndIsOnlyTurnedOnByTheUser() = run { extensions ->
        registry.hasOnlyProgram = true
        extensions.installOwl()
        until { programs.asking?.id == "night.owl" }
        assertEquals(1, plugins.received.size)
        assertNull(programs.running)
        programs.turnOn("night.owl")
        assertEquals(1, programs.running?.folders?.size)

        extensions.remove("night.owl")
        until { extensions.installed.isEmpty() }
        assertNull(programs.running)
        assertTrue(plugins.installed.isEmpty())
    }

    @Test
    fun anUpdateIsFoundAndItsThemeReadAgain() = run { extensions ->
        extensions.installOwl()
        themes.isOpen = false
        themes.choose("night.owl/Night Owl")
        until { themes.current.id == "night.owl/Night Owl" }
        val old = themes.current

        registry.version = "1.1.0"
        extensions.checkUpdates()
        until { !extensions.isChecking }
        assertEquals(setOf("night.owl"), extensions.updates.keys)
        extensions.installOwl()
        until { themes.current !== old && themes.current.id == old.id }
        assertTrue(extensions.updates.isEmpty())
        assertTrue("the user has chosen already", !themes.isOpen)
    }

    @Test
    fun onlyTheLatestSearchCounts() = run { extensions ->
        extensions.onQuery(TextFieldValue("a"))
        extensions.onQuery(TextFieldValue("ab"))
        until { !extensions.isSearching }
        assertEquals(listOf("search ab 0"), registry.asked)
        assertEquals(listOf("night.owl", "night.bat"), extensions.offers.map { it.id })
        assertTrue(extensions.hasMore)
        extensions.loadMore()
        until { extensions.offers.size == 3 }
        assertEquals("night.cat", extensions.offers.last().id)
    }

    @Test
    fun withoutInternetTheReasonIsShown() = run { extensions ->
        registry.failure = UnknownHostException("open-vsx.org")
        extensions.search()
        until { !extensions.isSearching }
        assertEquals(R.string.registry_is_unreachable, extensions.problem?.id)
        extensions.install(registry.offer())
        until { extensions.installing == null }
        assertEquals(R.string.could_not_install, notices.current?.message?.id)
        assertTrue(extensions.installed.isEmpty())
    }

    @Test
    fun aCancelledDownloadLeavesNothingAndSaysNothing() = run { extensions ->
        registry.isEndless = true
        extensions.install(registry.offer())
        until { (extensions.installing?.bytes ?: 0) > 0 }
        extensions.cancel()
        assertNull(extensions.installing)
        until { registry.wasStopped }
        assertNull(notices.current)
        assertTrue(extensions.installed.isEmpty())
    }

    @Test
    fun anInstalledExtensionIsShownWithoutAskingTheRegistry() = run { extensions ->
        extensions.installOwl()
        registry.asked.clear()
        extensions.open(extensions.installed.single())
        assertEquals("night.owl", extensions.page?.id)
        assertTrue(registry.asked.isEmpty())
    }
}
