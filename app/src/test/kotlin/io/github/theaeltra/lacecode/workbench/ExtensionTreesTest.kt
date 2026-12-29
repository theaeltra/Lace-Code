package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.language.RpcFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionTreesTest {
    private val told = mutableListOf<String>()
    private var failure: String? = null

    /** By parent. Null is the panel itself. */
    private val children = mutableMapOf<Int?, List<JSONObject>>()

    private fun entry(id: Int, label: String, state: String = "none") =
        JSONObject().put("id", id).put("label", label).put("state", state)

    private fun run(test: suspend (ExtensionTrees) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val trees = ExtensionTrees(
            scope = scope,
            ask = { _, params ->
                failure?.let { throw RpcFailure(1, it) }
                val parent = if (params.has("parent")) params.getInt("parent") else null
                JSONObject().put("items", JSONArray(children[parent].orEmpty()))
            },
            tell = { method, params -> told += "$method ${params.getInt("item")}" },
        )
        trees.onViews(JSONObject("""{"views": [{"id": "todo", "name": "Todos", "badge": 2}, {"id": "other", "name": "Other"}]}"""))
        try {
            test(trees)
        } finally {
            scope.cancel()
        }
    }

    private fun ExtensionTrees.labels() = lines("todo").map { "${it.depth} ${it.entry.label}" }

    @Test
    fun entriesOpenAndClose() = run { trees ->
        children[null] = listOf(entry(1, "a", "collapsed"), entry(2, "b", "expanded"))
        children[1] = listOf(entry(3, "inside a"))
        children[2] = listOf(entry(4, "inside b"))
        assertEquals(2, trees.views.first().badge)
        assertFalse(trees.isLoaded("todo"))

        trees.load("todo")
        until { trees.isLoaded("todo") }
        assertEquals(listOf("0 a", "0 b", "1 inside b"), trees.labels())

        trees.toggle("todo", trees.lines("todo").first())
        until { trees.lines("todo").size == 4 }
        assertEquals(listOf("0 a", "1 inside a", "0 b", "1 inside b"), trees.labels())

        trees.toggle("todo", trees.lines("todo")[2])
        assertEquals(listOf("0 a", "1 inside a", "0 b"), trees.labels())
        trees.select("todo", trees.lines("todo")[1])
        assertEquals(listOf("lace/treeExpand 1", "lace/treeExpand 2", "lace/treeSelect 3"), told)
    }

    @Test
    fun whatIsOpenStaysOpenWhenEverythingIsNew() = run { trees ->
        children[null] = listOf(entry(1, "a", "collapsed"))
        children[1] = listOf(entry(3, "old"))
        trees.load("todo")
        until { trees.isLoaded("todo") }
        trees.toggle("todo", trees.lines("todo").first())
        until { trees.lines("todo").size == 2 }

        children[null] = listOf(entry(11, "a", "collapsed"))
        children[11] = listOf(entry(12, "new"))
        trees.onChanged(JSONObject("""{"view": "todo", "items": null}"""))
        until { trees.labels() == listOf("0 a", "1 new") }

        children[11] = listOf(entry(12, "newer"))
        trees.onChanged(JSONObject("""{"view": "todo", "items": [11]}"""))
        until { trees.labels() == listOf("0 a", "1 newer") }
    }

    @Test
    fun theSameEntryMayAppearTwiceAndInsideItself() = run { trees ->
        children[null] = listOf(entry(1, "a", "expanded"), entry(1, "a", "expanded"))
        children[1] = listOf(entry(1, "a", "expanded"))
        trees.load("todo")
        until { trees.isLoaded("todo") }
        val lines = trees.lines("todo")
        assertEquals(lines.size, lines.map { it.place }.toSet().size)
        assertTrue(lines.size < 100)
    }

    @Test
    fun aFailureIsShownUntilItWorks() = run { trees ->
        failure = "no such file"
        trees.load("todo")
        until { trees.problems["todo"] == "no such file" }
        failure = null
        children[null] = listOf(entry(1, "a"))
        trees.reload("todo")
        until { trees.problems.isEmpty() && trees.labels() == listOf("0 a") }
    }

    @Test
    fun panelsThatAreGoneAreForgotten() = run { trees ->
        children[null] = listOf(entry(1, "a"))
        trees.load("todo")
        until { trees.isLoaded("todo") }
        trees.onViews(JSONObject("""{"views": [{"id": "other", "name": "Other"}]}"""))
        assertFalse(trees.isLoaded("todo"))
        trees.clear()
        assertTrue(trees.views.isEmpty())
    }
}
