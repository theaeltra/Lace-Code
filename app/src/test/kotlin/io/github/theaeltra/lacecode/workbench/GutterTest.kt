package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.host.GitBlob
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostPath
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GutterTest {
    private val index = mutableMapOf<String, String>()
    private val reads = mutableListOf<String>()
    private var isOffline = false
    private var drawn = 0

    private fun TestScope.gutter() = Gutter(
        scope = this,
        staged = { path ->
            if (isOffline) throw HostException("disconnected", "")
            reads += path.text
            index[path.text]?.let { GitBlob(it, it.encodeToByteArray()) }
        },
        redraw = { drawn++ },
    )

    private fun file(path: String, text: FakeText) =
        OpenFile(path, HostPath(path), preview = false).apply { content = Content.Ready(text) }

    @Test
    fun typingComparesAgainWithoutReadingAgain() = runTest {
        index["/p/a"] = "one"
        val text = FakeText("one".encodeToByteArray())
        val file = file("/p/a", text)
        val gutter = gutter()
        gutter.onChanged(file)
        advanceUntilIdle()
        gutter.onChanged(file)
        text.type("x")
        gutter.onChanged(file)
        text.type("y")
        gutter.onChanged(file)
        advanceUntilIdle()
        assertEquals(listOf("/p/a"), reads)
        assertEquals(listOf<String?>("one", "one"), text.comparisons)
        assertEquals(2, drawn)
    }

    @Test
    fun stagingChangesTheMarks() = runTest {
        index["/p/a"] = "one"
        val text = FakeText("two".encodeToByteArray())
        val gutter = gutter()
        gutter.onChanged(file("/p/a", text))
        advanceUntilIdle()
        gutter.onRefreshed()
        advanceUntilIdle()
        assertEquals("Nothing was staged", 1, text.comparisons.size)
        index["/p/a"] = "two"
        gutter.onRefreshed()
        advanceUntilIdle()
        assertEquals(listOf<String?>("one", "two"), text.comparisons)
    }

    @Test
    fun marksStayWhileThereIsNoConnection() = runTest {
        index["/p/a"] = "one"
        val text = FakeText("two".encodeToByteArray())
        val gutter = gutter()
        gutter.onChanged(file("/p/a", text))
        advanceUntilIdle()
        isOffline = true
        gutter.onRefreshed()
        advanceUntilIdle()
        assertEquals(1, text.comparisons.size)
    }

    @Test
    fun anUnknownFileLosesItsMarks() = runTest {
        index["/p/a"] = "one"
        val text = FakeText("two".encodeToByteArray())
        val gutter = gutter()
        gutter.onChanged(file("/p/a", text))
        advanceUntilIdle()
        index.clear()
        gutter.onRefreshed()
        advanceUntilIdle()
        assertEquals(listOf("one", null), text.comparisons)
    }
}
