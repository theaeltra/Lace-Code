package io.github.theaeltra.lacecode.workbench

import androidx.compose.ui.text.input.TextFieldValue
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostPath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class NewProjectTest {
    private val home = HostPath("/home")
    private val projects = home.child("projects")
    private val files = FakeFiles().apply { folders += listOf("/home", "/home/projects") }
    private val picked = mutableListOf<HostPath>()

    private fun run(isNewProject: Boolean, test: suspend (FolderBrowser) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val browser = FolderBrowser(scope, files, home, 0, 0, isNewProject) { picked += it }
        try {
            browser.start(listOf(projects, home))
            until { browser.contents is Contents.Loaded }
            test(browser)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun createsTheProjectAndPicksIt() = run(isNewProject = true) { browser ->
        browser.choose()
        assertTrue(picked.isEmpty())
        browser.input!!.text = TextFieldValue("app")
        browser.submitInput()
        until { picked.isNotEmpty() }
        assertEquals(listOf(projects.child("app")), picked)
        assertTrue("/home/projects/app" in files.folders)
    }

    @Test
    fun aFailureKeepsTheName() = run(isNewProject = true) { browser ->
        browser.choose()
        val input = browser.input!!
        input.text = TextFieldValue("app")
        files.failure = "no_space"
        browser.submitInput()
        until { input.error != null }
        assertNotNull(browser.input)
        assertFalse(input.isBusy)
        assertTrue(picked.isEmpty())
    }

    @Test
    fun anOrdinaryBrowserPicksTheShownFolder() = run(isNewProject = false) { browser ->
        browser.choose()
        assertEquals(listOf(projects), picked)
    }

    @Test
    fun recognizesSharedStorage() {
        assertTrue(isOnSharedStorage(HostPath("/home/storage/shared/app"), home))
        assertTrue(isOnSharedStorage(HostPath("/storage/emulated/0/app"), home))
        assertTrue(isOnSharedStorage(HostPath("/sdcard"), home))
        assertFalse(isOnSharedStorage(HostPath("/home/projects/storage"), home))
        assertFalse(isOnSharedStorage(HostPath("/home/storages"), home))
    }

    @Test
    fun copiesAProjectNextToOneWithTheSameName() = runBlocking {
        files.folders += listOf("/sdcard", "/sdcard/app")
        files["/sdcard/app/a.txt"] = "new"
        val first = files.copyInto(projects, HostPath("/sdcard/app"))
        val second = files.copyInto(projects, HostPath("/sdcard/app"))
        assertEquals(projects.child("app"), first)
        assertTrue(first != second)
        assertEquals("new", files[first.child("a.txt").text])
        assertEquals("new", files[second.child("a.txt").text])
        assertEquals("new", files["/sdcard/app/a.txt"])
    }

    @Test
    fun aFailedCopyIsReported() = runBlocking {
        files.failure = "no_space"
        try {
            files.copyInto(projects, HostPath("/sdcard/app"))
            fail()
        } catch (error: HostException) {
            assertEquals("no_space", error.code)
        }
    }
}
