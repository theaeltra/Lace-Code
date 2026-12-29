package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.agent.objects
import io.github.theaeltra.lacecode.agent.text
import io.github.theaeltra.lacecode.agent.visibleProse
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.language.RpcFailure
import io.github.theaeltra.lacecode.language.pathOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject

/** A panel of an extension. */
internal data class TreeView(
    val id: String,
    val name: String,
    /** The group that VS Code would show it in. */
    val container: String?,
    val description: String?,
    val message: String?,
    val badge: Int?,
)

internal class TreeEntry(
    val id: Int,
    val label: String,
    val description: String?,
    val path: HostPath?,
    val hasChildren: Boolean,
    val startsOpen: Boolean,
    val hasMenu: Boolean,
    /** What a tap runs. */
    val command: JSONObject?,
)

/** A visible line of a panel. [place] is unique in it, [name] stays the same when the panel is read again. */
internal class TreeLine(
    val entry: TreeEntry,
    val place: String,
    val name: String,
    val depth: Int,
    val isOpen: Boolean,
)

/** The panels of extensions. Their content is asked for when they are shown. Only for the main thread. */
internal class ExtensionTrees(
    private val scope: CoroutineScope,
    private val ask: suspend (method: String, params: JSONObject) -> Any?,
    private val tell: (method: String, params: JSONObject) -> Unit,
) {
    var views by mutableStateOf(emptyList<TreeView>())
        private set

    /** What went wrong, by panel. */
    val problems = mutableStateMapOf<String, String>()

    /** For each panel: the children of each entry. */
    private val content = mutableStateMapOf<String, Map<Int, List<TreeEntry>>>()

    /** What the user opened or closed, by panel and name. */
    private val opened = mutableStateMapOf<Pair<String, String>, Boolean>()

    /** Counts how often a panel was read from the top, so that late answers are dropped. */
    private val turns = HashMap<String, Int>()

    fun isLoaded(view: String) = view in content

    fun clear() {
        views = emptyList()
        content.clear()
        problems.clear()
        turns.keys.toList().forEach { turns[it] = turns.getValue(it) + 1 }
    }

    fun onViews(params: JSONObject) {
        views = params.objects("views").mapNotNull {
            TreeView(
                id = it.text("id") ?: return@mapNotNull null,
                name = plainLabel(it.text("name").orEmpty()),
                container = it.text("container")?.let(::plainLabel),
                description = it.text("description")?.let(::plainLabel),
                message = it.text("message")?.let(::visibleProse),
                badge = it.optInt("badge").takeIf { count -> count > 0 },
            )
        }.distinctBy { it.id }
        val known = views.mapTo(HashSet()) { it.id }
        for (gone in content.keys.filter { it !in known }) content.remove(gone)
    }

    fun onChanged(params: JSONObject) {
        val view = params.text("view") ?: return
        val content = content[view] ?: return
        val items = params.optJSONArray("items")
        if (items == null) {
            reload(view)
            return
        }
        val changed = List(items.length()) { items.optInt(it) }.toSet()
        for (line in lines(view)) {
            if (line.entry.id in changed && line.entry.id in content) read(view, line.entry.id, line.name)
        }
    }

    /** Reads the panel unless that was done before. */
    fun load(view: String) {
        if (!isLoaded(view)) reload(view)
    }

    fun reload(view: String) {
        turns[view] = (turns[view] ?: 0) + 1
        read(view, ROOT, "")
    }

    fun toggle(view: String, line: TreeLine) {
        val isOpen = !line.isOpen
        opened[view to line.name] = isOpen
        tell("lace/treeExpand", JSONObject().put("view", view).put("item", line.entry.id).put("isExpanded", isOpen))
        if (isOpen && line.entry.id !in content[view].orEmpty()) read(view, line.entry.id, line.name)
    }

    fun select(view: String, line: TreeLine) =
        tell("lace/treeSelect", JSONObject().put("view", view).put("item", line.entry.id))

    fun lines(view: String): List<TreeLine> {
        val content = content[view] ?: return emptyList()
        val lines = ArrayList<TreeLine>()
        fun add(parent: Int, place: String, name: String, depth: Int) {
            content[parent].orEmpty().forEachIndexed { index, entry ->
                val ownName = "$name/${entry.label}"
                val line = TreeLine(entry, "$place/$index", ownName, depth, isOpen(view, ownName, entry))
                lines += line
                if (line.isOpen && depth < DEEPEST) add(entry.id, line.place, ownName, depth + 1)
            }
        }
        add(ROOT, "", "", 0)
        return lines
    }

    private fun isOpen(view: String, name: String, entry: TreeEntry) =
        entry.hasChildren && (opened[view to name] ?: entry.startsOpen)

    private fun read(view: String, parent: Int, name: String) {
        val turn = turns[view]
        scope.launch {
            try {
                val found = HashMap<Int, List<TreeEntry>>()
                fetch(view, parent, name, found, depth = 0)
                if (turn != turns[view]) return@launch
                content[view] = if (parent == ROOT) found else content[view].orEmpty() + found
                problems -= view
            } catch (error: RpcFailure) {
                if (turn == turns[view]) problems[view] = visibleProse(error.message.orEmpty())
            }
        }
    }

    private suspend fun fetch(
        view: String,
        parent: Int,
        name: String,
        found: MutableMap<Int, List<TreeEntry>>,
        depth: Int,
    ) {
        val params = JSONObject().put("view", view)
        if (parent != ROOT) params.put("parent", parent)
        val entries = (ask("lace/treeChildren", params) as? JSONObject)?.objects("items").orEmpty().map(::entry)
        found[parent] = entries
        if (depth == DEEPEST) return
        for (entry in entries) {
            val ownName = "$name/${entry.label}"
            if (entry.id !in found && isOpen(view, ownName, entry)) fetch(view, entry.id, ownName, found, depth + 1)
        }
    }

    private fun entry(json: JSONObject) = TreeEntry(
        id = json.optInt("id"),
        label = plainLabel(json.text("label").orEmpty().replace('\n', ' ')),
        description = json.text("description")?.let { plainLabel(it.replace('\n', ' ')) },
        path = json.text("uri")?.let(::pathOf),
        hasChildren = json.text("state").let { it == "collapsed" || it == "expanded" },
        startsOpen = json.text("state") == "expanded",
        hasMenu = json.optBoolean("hasMenu"),
        command = json.optJSONObject("command"),
    )

    private companion object {
        /** Stands for the panel itself. */
        const val ROOT = -1
        const val DEEPEST = 20
    }
}
