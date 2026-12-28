package io.github.theaeltra.lacecode.host

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostGitTest {
    @Test
    fun readsTheState() {
        val state = gitState(
            JSONObject(
                """
                {"root":"/p","git_dir":"/p/.git","branch":"main","commit":"abc","upstream":"origin/main",
                 "ahead":2,"behind":1,"operation":"cherry_pick","message":"Pick","truncated":true,
                 "entries":[
                   {"path":"src/new.rs","original":"src/old.rs","index":"R","worktree":"M"},
                   {"path":{"raw":"61ff"},"index":".","worktree":"?"},
                   {"path":"c","index":"U","worktree":"U","conflict":true},
                   {"path":"lib","index":".","worktree":"M","submodule":true}
                 ]}
                """,
            ),
        )!!
        assertEquals(HostPath("/p"), state.root)
        assertEquals(HostPath("/p/.git"), state.gitDir)
        assertEquals("main", state.branch)
        assertEquals("origin/main", state.upstream)
        assertEquals(2, state.ahead)
        assertEquals(1, state.behind)
        assertEquals(GitOperation.CherryPick, state.operation)
        assertEquals("Pick", state.message)
        assertTrue(state.isTruncated)

        val (renamed, raw, conflict, submodule) = state.entries
        assertEquals(HostPath("/p/src/new.rs"), renamed.path)
        assertEquals(HostPath("/p/src/old.rs"), renamed.original)
        assertEquals('R', renamed.index)
        assertEquals('M', renamed.worktree)
        assertEquals(HostPath("/p/a\uDCFF"), raw.path)
        assertTrue(conflict.isConflict)
        assertTrue(submodule.isSubmodule)
    }

    @Test
    fun readsWhatIsMissing() {
        assertNull(gitState(JSONObject("""{"ahead":0,"behind":0,"entries":[],"truncated":false}""")))
        val fresh = gitState(JSONObject("""{"root":"/p","ahead":0,"behind":0,"entries":[],"truncated":false}"""))!!
        assertEquals(GitState(HostPath("/p")), fresh)
    }

    @Test
    fun handsOnTheNewestProgress() {
        val lines = mutableListOf<String>()
        val progress = ProgressLines { lines += it }
        progress.take("Counting: 1%\rCounting: 2%\rCoun".toByteArray())
        progress.take("ting: 3%".toByteArray())
        progress.take("\r\n".toByteArray())
        assertEquals(listOf("Counting: 2%", "Counting: 3%"), lines)
    }
}
