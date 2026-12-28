package io.github.theaeltra.lacecode.workbench

import androidx.compose.ui.text.input.TextFieldValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.editor.DiffChange
import io.github.theaeltra.lacecode.editor.TextDiff
import io.github.theaeltra.lacecode.host.Discarded
import io.github.theaeltra.lacecode.host.GitAction
import io.github.theaeltra.lacecode.host.GitBlob
import io.github.theaeltra.lacecode.host.GitBranch
import io.github.theaeltra.lacecode.host.GitEntry
import io.github.theaeltra.lacecode.host.GitOperation
import io.github.theaeltra.lacecode.host.GitState
import io.github.theaeltra.lacecode.host.GitSwitch
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostGit
import io.github.theaeltra.lacecode.host.HostPath
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private val ROOT = HostPath("/p")

private fun entry(name: String, index: Char, worktree: Char, original: String? = null, isConflict: Boolean = false) =
    GitEntry(ROOT.child(name), original?.let { ROOT.child(it) }, index, worktree, isConflict, isSubmodule = false)

/** Answers with [state] and notes what it is asked to do. */
private class FakeGit(private val files: FakeFiles) : HostGit {
    var state: GitState? = GitState(ROOT, branch = "main", commit = "1")
    val calls = mutableListOf<String>()
    val head = mutableMapOf<String, String>()
    val index = mutableMapOf<String, String>()
    val failures = mutableMapOf<String, HostException>()
    var branches = emptyList<GitBranch>()

    private fun call(name: String, detail: String = "") {
        calls += "$name $detail".trim()
        failures[name]?.let { throw it }
    }

    private fun names(paths: List<HostPath>) = paths.joinToString(",") { it.relativeTo(ROOT) }

    override suspend fun status(folder: HostPath): GitState? {
        failures["status"]?.let { throw it }
        return state
    }

    override suspend fun content(root: HostPath, path: HostPath, fromHead: Boolean): GitBlob? {
        val text = (if (fromHead) head else index)[path.text] ?: return null
        return GitBlob("id:$text", text.toByteArray())
    }

    override suspend fun stage(root: HostPath, paths: List<HostPath>) = call("stage", names(paths))

    override suspend fun unstage(root: HostPath, paths: List<HostPath>) = call("unstage", names(paths))

    override suspend fun stageContent(root: HostPath, path: HostPath, expected: String?, content: ByteArray) {
        call("stageContent", names(listOf(path)))
        if (expected != index[path.text]?.let { "id:$it" }) throw HostException("conflict", "")
        index[path.text] = String(content)
    }

    override suspend fun discard(root: HostPath, paths: List<HostPath>): List<Discarded> {
        call("discard", names(paths))
        return paths.map { path ->
            val id = if (path.text in files.content) files.trash(path) else null
            index[path.text]?.let { files[path.text] = it }
            Discarded(path, id)
        }
    }

    override suspend fun commit(root: HostPath, message: String, amend: Boolean) =
        call("commit", if (amend) "$message (amend)" else message)

    override suspend fun branches(root: HostPath) = branches

    override suspend fun switchTo(root: HostPath, branch: String, how: GitSwitch) = call("switch", "$branch $how")

    override suspend fun run(root: HostPath, action: GitAction, onProgress: (String) -> Unit) = call(action.wire)

    override suspend fun clone(url: String, path: HostPath, onProgress: (String) -> Unit) = path
}

class SourceControlTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val disk = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val files = FakeFiles()
    private val git = FakeGit(files)
    private val notices = Notices()
    private val terminal = mutableListOf<String>()
    private var isTrusted = true
    private lateinit var scope: CoroutineScope

    @After
    fun stop() = disk.close()

    private fun run(vararg entries: GitEntry, test: suspend (SourceControl, Editors) -> Unit) = runBlocking {
        scope = CoroutineScope(coroutineContext + SupervisorJob())
        val storage = AppStorage(folder.root).project(ROOT)
        val editors = Editors(scope, files, storage, notices, disk) { bytes, _ -> FakeText(bytes) }
        git.state = git.state?.copy(entries = entries.toList())
        val control = SourceControl(
            scope,
            ROOT,
            git,
            files,
            editors,
            notices,
            isTrusted = { isTrusted },
            onTreeChanged = {},
            openTerminal = { terminal += it },
        )
        try {
            editors.restore(storage.session())
            control.refresh()
            if (isTrusted) until { control.isKnown }
            test(control, editors)
        } finally {
            scope.cancel()
        }
    }

    private suspend fun edit(editors: Editors, path: String, added: String): OpenFile {
        editors.open(HostPath(path), keep = true)
        until { editors.active?.text != null && editors.active?.path?.text == path }
        val file = editors.active!!
        (file.text as FakeText).type(added)
        editors.onChanged(file)
        return file
    }

    private suspend fun idle(control: SourceControl) = until { control.busy == null }

    @Test
    fun listsChangesByGroup() {
        val state = GitState(
            ROOT,
            entries = listOf(
                entry("both", 'M', 'M'),
                entry("new", '?', '?'),
                entry("moved", 'R', '.', original = "old"),
                entry("fight", 'U', 'U', isConflict = true),
            ),
        )
        assertEquals(
            listOf("both M Staged", "both M Changes", "new U Changes", "moved R Staged", "fight ! Merge"),
            changesOf(state).map { "${it.path.name} ${it.letter} ${it.group}" },
        )
        assertEquals(
            listOf("/p/both", "/p/new", "/p/moved", "/p/old", "/p/fight"),
            SourceControl.pathsOf(changesOf(state)).map { it.text },
        )
    }

    @Test
    fun colorsFilesAndTheFoldersAroundThem() {
        val changes = changesOf(
            GitState(
                ROOT,
                entries = listOf(
                    entry("a/new", '?', '?'),
                    entry("a/b/file", 'A', 'M'),
                    entry("c/fight", 'U', 'U', isConflict = true),
                    entry("c/file", '.', 'M'),
                ),
            ),
        )
        val decorations = decorationsOf(ROOT, changes)
        assertEquals(Decoration('M', colorOf('M')), decorations[HostPath("/p/a/b/file")])
        assertEquals(Decoration(null, colorOf('M')), decorations[HostPath("/p/a")])
        assertEquals(Decoration(null, colorOf('!')), decorations[HostPath("/p/c")])
        assertNull(decorations[ROOT])
    }

    @Test
    fun doesNothingInAFolderThatIsNotTrusted() {
        isTrusted = false
        git.failures["status"] = HostException("internal", "must not be asked")
        run(entry("a", '.', 'M')) { control, _ ->
            assertFalse(control.isKnown)
            assertNull(control.repository)
            control.stage(control.changes)
            control.commit()
            idle(control)
            assertEquals(emptyList<String>(), git.calls)
            assertNull(control.problem)
        }
    }

    @Test
    fun commitsEverythingWhenNothingIsStaged() {
        files["/p/a"] = "one"
        run(entry("a", '.', 'M'), entry("b", '?', '?')) { control, editors ->
            edit(editors, "/p/a", " two")
            control.message = TextFieldValue("  Work \n")
            assertTrue(control.canCommit)
            control.commit()
            until { git.calls.size == 2 && control.busy == null }
            assertEquals(listOf("stage a,b", "commit Work"), git.calls)
            assertEquals("one two", files["/p/a"])
            assertEquals("", control.message.text)
        }
    }

    @Test
    fun commitsOnlyWhatIsStaged() = run(entry("a", 'M', '.'), entry("b", '.', 'M')) { control, _ ->
        control.message = TextFieldValue("Work")
        control.commit()
        until { git.calls.isNotEmpty() && control.busy == null }
        assertEquals(listOf("commit Work"), git.calls)
    }

    @Test
    fun doesNotCommitWhenSavingFails() {
        files["/p/a"] = "one"
        run(entry("a", '.', 'M')) { control, editors ->
            val file = edit(editors, "/p/a", " two")
            files.saveFailure = "no_space"
            control.message = TextFieldValue("Work")
            control.commit()
            until { notices.current != null && control.busy == null }
            assertEquals(emptyList<String>(), git.calls)
            assertEquals("Work", control.message.text)
            assertTrue(file.isDirty)
        }
    }

    @Test
    fun keepsTheMessageAndShowsWhatGitSays() = run(entry("a", 'M', '.')) { control, _ ->
        git.failures["commit"] = HostException("git_failed", "hook says no")
        control.message = TextFieldValue("Work")
        control.commit()
        until { control.failure != null && control.busy == null }
        assertEquals(Message(R.string.git_says, "hook says no"), control.failure?.message)
        assertNull(control.failure?.offer)
        assertEquals("Work", control.message.text)
    }

    @Test
    fun offersToMergeWhenBothSidesHaveCommits() {
        git.state = git.state?.copy(upstream = "origin/main", ahead = 1, behind = 1)
        run { control, _ ->
            git.failures["pull"] = HostException("git_failed", "divergent")
            control.sync()
            until { control.failure != null && control.busy == null }
            assertEquals(GitOffer.Merge, control.failure?.offer)
            assertEquals(listOf("pull"), git.calls)
            control.accept(GitOffer.Merge)
            until { git.calls.size == 2 && control.busy == null }
            assertEquals("pull_merge", git.calls.last())
            assertNull(control.failure)
        }
    }

    @Test
    fun offersATerminalToSignIn() {
        git.state = git.state?.copy(upstream = "origin/main", ahead = 1)
        run { control, _ ->
            git.failures["push"] = HostException("credentials_needed", "no")
            control.push()
            until { control.failure != null && control.busy == null }
            control.accept(control.failure!!.offer!!)
            assertEquals(listOf("git push"), terminal)
        }
    }

    @Test
    fun publishesABranchThatHasNoUpstream() = run { control, _ ->
        control.sync()
        until { git.calls.isNotEmpty() && control.busy == null }
        assertEquals(listOf("publish"), git.calls)
    }

    @Test
    fun discardsWithTheUnsavedTextAndBringsItBack() {
        files["/p/a"] = "mine"
        git.index["/p/a"] = "staged"
        run(entry("a", '.', 'M')) { control, editors ->
            val file = edit(editors, "/p/a", " and more")
            control.discard(control.changes)
            until { notices.current != null && control.busy == null }
            assertEquals("staged", files["/p/a"])
            until { (file.text as FakeText).text == "staged" }

            notices.current!!.action!!.run()
            until { files["/p/a"] == "mine and more" && control.busy == null }
            until { (file.text as FakeText).text == "mine and more" }
        }
    }

    @Test
    fun takesThePreparedMessageOnlyWhileItIsNeeded() = run { control, _ ->
        git.state = git.state?.copy(operation = GitOperation.Merge, message = "Merge x")
        control.refresh()
        until { control.message.text == "Merge x" }
        git.state = git.state?.copy(operation = null, message = null)
        control.refresh()
        until { control.message.text.isEmpty() }
    }

    @Test
    fun switchesToALocalBranchInsteadOfTrackingAgain() = run { control, _ ->
        fun branch(name: String, isRemote: Boolean) = GitBranch(name, isRemote, isCurrent = false, null, "")
        val known = branch("origin/work", isRemote = true)
        val other = branch("origin/other", isRemote = true)
        git.branches = listOf(branch("work", isRemote = false), known, other)
        control.pickBranch()
        until { control.branches != null }
        control.switchTo(known)
        control.switchTo(other)
        until { git.calls.size == 2 && control.busy == null }
        assertEquals(listOf("switch work Switch", "switch origin/other Track"), git.calls)
    }

    @Test
    fun namesAClone() {
        assertEquals("Lace-Code", repositoryName(" https://github.com/theaeltra/Lace-Code.git/ "))
        assertEquals("code", repositoryName("git@host:code.git"))
        assertEquals("code", repositoryName("/srv/code/.git"))
        assertNull(repositoryName("  "))
        assertNull(repositoryName("https://host/.."))
    }

    @Test
    fun trustsWhatIsInsideATrustedFolder() {
        val state = AppState(trusted = setOf(HostPath("/home/projects")))
        assertTrue(state.trusts(HostPath("/home/projects/a")))
        assertFalse(state.trusts(HostPath("/home/projects2")))
        assertFalse(state.trusts(HostPath("/home")))
    }

    // Comparing

    /** Every line that differs is a change of its own. Both sides need the same number of lines. */
    private fun byLine(old: String, new: String): TextDiff {
        val pairs = old.lines().zip(new.lines())
        val changes = pairs.indices.filter { pairs[it].first != pairs[it].second }
        return TextDiff(changes.map { DiffChange(it, it + 1, it, it + 1) }, emptyList())
    }

    private suspend fun review(control: SourceControl, editors: Editors): GitReview {
        val review = GitReview(
            scope,
            control,
            control.changes.single(),
            files,
            editors,
            notices,
            compare = { old, new, _ -> byLine(String(old), String(new)) },
            splice = { base, part ->
                val lines = String(base).lines()
                val source = String(part.source).lines().subList(part.sourceFirst, part.sourceEnd)
                (lines.take(part.first) + source + lines.drop(part.end)).joinToString("\n").toByteArray()
            },
        )
        review.load()
        until { review.diff != null || review.problem != null }
        return review
    }

    @Test
    fun stagesOneOfSeveralChanges() {
        git.index["/p/a"] = "a\nb\nc"
        files["/p/a"] = "A\nb\nC"
        run(entry("a", '.', 'M')) { control, editors ->
            val review = review(control, editors)
            review.stage(review.diff!!.changes[1])
            until { review.diff?.changes?.size == 1 && control.busy == null }
            assertEquals("a\nb\nC", git.index["/p/a"])
            assertEquals("A\nb\nC", files["/p/a"])

            review.stage(review.diff!!.changes.single())
            until { git.calls.last() == "stage a" }
        }
    }

    @Test
    fun doesNotReplaceWhatWasStagedMeanwhile() {
        git.index["/p/a"] = "a\nb\nc"
        files["/p/a"] = "A\nb\nC"
        run(entry("a", '.', 'M')) { control, editors ->
            val review = review(control, editors)
            git.index["/p/a"] = "x\nb\nc"
            review.stage(review.diff!!.changes[1])
            until { notices.current != null && control.busy == null }
            assertEquals("x\nb\nc", git.index["/p/a"])
        }
    }

    @Test
    fun unstagesOneOfSeveralChanges() {
        git.head["/p/a"] = "a\nb\nc"
        git.index["/p/a"] = "A\nb\nC"
        run(entry("a", 'M', '.')) { control, editors ->
            val review = review(control, editors)
            review.unstage(review.diff!!.changes[0])
            until { review.diff?.changes?.size == 1 }
            assertEquals("a\nb\nC", git.index["/p/a"])
        }
    }

    @Test
    fun discardsOneChangeInAFileAndUndoesIt() {
        git.index["/p/a"] = "a\nb\nc"
        files["/p/a"] = "A\nb\nC"
        run(entry("a", '.', 'M')) { control, editors ->
            val review = review(control, editors)
            review.discard(review.diff!!.changes[0])
            until { files["/p/a"] == "a\nb\nC" && review.canUndo }
            review.undo()
            until { files["/p/a"] == "A\nb\nC" }
            assertFalse(review.canUndo)
        }
    }

    @Test
    fun discardingInUnsavedTextLeavesTheFileAlone() {
        git.index["/p/a"] = "a\nb"
        files["/p/a"] = "A\nb"
        run(entry("a", '.', 'M')) { control, editors ->
            val file = edit(editors, "/p/a", "!")
            val review = review(control, editors)
            assertEquals(2, review.diff?.changes?.size)
            review.discard(review.diff!!.changes[0])
            until { (file.text as FakeText).text == "a\nb!" }
            assertEquals("A\nb", files["/p/a"])
            until { review.canUndo }
            review.undo()
            until { (file.text as FakeText).text == "A\nb!" }
        }
    }
}
