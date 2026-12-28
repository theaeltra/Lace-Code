package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.FolderEntry
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostText

/** What is known about a folder in the tree. */
internal sealed interface Contents {
    data object Loading : Contents

    data class Loaded(val entries: List<FolderEntry>, val truncated: Boolean = false) : Contents

    data class Failed(val message: Message) : Contents
}

internal sealed interface TreeRow {
    val key: String
    val depth: Int

    data class Item(
        val path: HostPath,
        val name: String,
        override val depth: Int,
        val isFolder: Boolean,
        val isExpanded: Boolean,
        val isLink: Boolean,
    ) : TreeRow {
        override val key get() = "item ${HostText.json(path.text)}"
    }

    data class Input(val input: NameInput, override val depth: Int) : TreeRow {
        override val key get() = "input"
    }

    data class Note(val folder: HostPath, override val depth: Int, val message: Message) : TreeRow {
        override val key get() = "note ${HostText.json(folder.text)}"
    }
}

internal enum class NameKind { NewFile, NewFolder, NewProject, Rename }

/** The text field in the tree for a new or changed name. */
internal class NameInput(val kind: NameKind, val parent: HostPath, val original: String = "", val isFolder: Boolean) {
    var text by mutableStateOf(TextFieldValue(HostText.display(original), selection = selection()))
    var error by mutableStateOf<Message?>(null)
    var isBusy by mutableStateOf(false)

    /** The name without its extension, since that part rarely changes. */
    private fun selection(): TextRange {
        val dot = if (isFolder) -1 else original.lastIndexOf('.')
        return TextRange(0, if (dot > 0) dot else original.length)
    }
}

/** VS Code hides these as well. */
private val HIDDEN = setOf(".git", ".svn", ".hg", ".DS_Store", "Thumbs.db")

/** The rows of the tree from top to bottom. */
internal fun flatten(
    root: HostPath,
    contents: Map<HostPath, Contents>,
    expanded: Set<HostPath>,
    input: NameInput?,
): List<TreeRow> = buildList {
    fun add(folder: HostPath, depth: Int) {
        if (input != null && input.kind != NameKind.Rename && input.parent == folder) add(TreeRow.Input(input, depth))
        when (val known = contents[folder]) {
            null, Contents.Loading -> Unit
            is Contents.Failed -> add(TreeRow.Note(folder, depth, known.message))
            is Contents.Loaded -> {
                for (entry in known.entries) {
                    if (entry.name in HIDDEN) continue
                    val path = folder.child(entry.name)
                    val isExpanded = entry.isFolder && path in expanded
                    if (input != null && input.kind == NameKind.Rename && input.parent.child(input.original) == path) {
                        add(TreeRow.Input(input, depth))
                    } else {
                        add(TreeRow.Item(path, entry.name, depth, entry.isFolder, isExpanded, entry.symlink))
                    }
                    if (isExpanded) add(path, depth + 1)
                }
                if (known.truncated) add(TreeRow.Note(folder, depth, Message(R.string.list_truncated)))
            }
        }
    }
    add(root, 0)
}

/** What is wrong with a name, or null. A new item may name folders on the way, like `src/lib.rs`. */
internal fun checkName(name: String, siblings: Collection<String>, isRename: Boolean): Int? {
    if (name.isBlank()) return R.string.name_is_empty
    if ('\u0000' in name) return R.string.name_is_invalid
    if (isRename && '/' in name) return R.string.name_has_slash
    val parts = name.split('/')
    if (parts.any { it.isBlank() || it == "." || it == ".." }) return R.string.name_is_invalid
    if (parts.any { HostText.encode(it).size > 255 }) return R.string.name_is_too_long
    if (parts.size == 1 && name in siblings) return R.string.name_exists
    return null
}

/** Without what lies inside another one of [paths], since it goes along with that. */
internal fun topmost(paths: Collection<HostPath>): List<HostPath> =
    paths.filter { path -> paths.none { it != path && path.isIn(it) } }

/** The folder that something dropped on [row] goes to. */
internal fun folderOf(row: TreeRow?, root: HostPath): HostPath = when (row) {
    is TreeRow.Item -> if (row.isFolder) row.path else row.path.parent ?: root
    is TreeRow.Input -> row.input.parent
    is TreeRow.Note -> row.folder
    null -> root
}

/** False inside the items themselves, and where all of them already are. */
internal fun canDrop(paths: List<HostPath>, folder: HostPath): Boolean =
    paths.none { folder.isIn(it) } && paths.any { it.parent != folder }
