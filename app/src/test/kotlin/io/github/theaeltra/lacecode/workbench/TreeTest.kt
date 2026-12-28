package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.FolderEntry
import io.github.theaeltra.lacecode.host.HostPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TreeTest {
    private val root = HostPath("/p")
    private val src = root.child("src")
    private val contents = mapOf(
        root to Contents.Loaded(
            listOf(FolderEntry(".git", true), FolderEntry("src", true), FolderEntry("a.txt", false)),
        ),
        src to Contents.Loaded(listOf(FolderEntry("main.rs", false)), truncated = true),
    )

    private fun names(rows: List<TreeRow>) = rows.map {
        val name = when (it) {
            is TreeRow.Item -> it.name
            is TreeRow.Input -> "<input>"
            is TreeRow.Note -> "<note>"
        }
        "${it.depth} $name"
    }

    @Test
    fun showsExpandedFolders() {
        assertEquals(listOf("0 src", "0 a.txt"), names(flatten(root, contents, emptySet(), null)))
        assertEquals(
            listOf("0 src", "1 main.rs", "1 <note>", "0 a.txt"),
            names(flatten(root, contents, setOf(src), null)),
        )
    }

    @Test
    fun putsTheNameFieldInPlace() {
        val new = NameInput(NameKind.NewFile, src, isFolder = false)
        assertEquals(
            listOf("0 src", "1 <input>", "1 main.rs", "1 <note>", "0 a.txt"),
            names(flatten(root, contents, setOf(src), new)),
        )
        val rename = NameInput(NameKind.Rename, root, "a.txt", isFolder = false)
        assertEquals(listOf("0 src", "0 <input>"), names(flatten(root, contents, emptySet(), rename)))
    }

    @Test
    fun rowKeysAreUnique() {
        val rows = flatten(root, contents, setOf(src), NameInput(NameKind.NewFolder, root, isFolder = true))
        assertEquals(rows.size, rows.map { it.key }.toSet().size)
    }

    @Test
    fun selectsTheNameWithoutItsExtension() {
        fun selected(name: String, isFolder: Boolean): String {
            val text = NameInput(NameKind.Rename, root, name, isFolder).text
            return text.text.substring(text.selection.min, text.selection.max)
        }
        assertEquals("archive.tar", selected("archive.tar.gz", false))
        assertEquals("my.folder", selected("my.folder", true))
        assertEquals(".gitignore", selected(".gitignore", false))
        assertEquals("Makefile", selected("Makefile", false))
    }

    @Test
    fun checksNames() {
        val siblings = listOf("a.txt")
        assertNull(checkName("b.txt", siblings, isRename = false))
        assertNull(checkName("new/deep/file.rs", siblings, isRename = false))
        assertEquals(R.string.name_exists, checkName("a.txt", siblings, isRename = false))
        assertEquals(R.string.name_is_empty, checkName("  ", siblings, isRename = false))
        assertEquals(R.string.name_has_slash, checkName("a/b", siblings, isRename = true))
        assertEquals(R.string.name_is_too_long, checkName("ü".repeat(128), siblings, isRename = false))
        for (name in listOf(".", "..", "../x", "a//b", "/a", "a\u0000")) {
            assertEquals(name, R.string.name_is_invalid, checkName(name, siblings, isRename = false))
        }
        assertTrue(checkName("ü".repeat(127), siblings, isRename = false) == null)
    }
}
