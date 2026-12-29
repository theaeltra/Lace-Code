package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.ChangeKind
import io.github.theaeltra.lacecode.agent.ChangedFile
import io.github.theaeltra.lacecode.editor.DiffChange
import io.github.theaeltra.lacecode.editor.compareTexts
import io.github.theaeltra.lacecode.host.HostFiles
import kotlinx.coroutines.CoroutineScope

/** Compares a file with how it was before a turn of an agent, and puts all or parts of it back. */
internal class TurnReview(
    scope: CoroutineScope,
    private val agents: Agents,
    private val session: AgentSession,
    private val turn: Long,
    private val file: ChangedFile,
    files: HostFiles,
    editors: Editors,
    notices: Notices,
    compare: Compare = ::compareTexts,
    splice: Splicer = ::spliceText,
) : WorkingReview(scope, files, editors, notices, compare, splice) {
    override val path = agents.pathOf(file.path)
    override val oldSide = R.string.side_before_turn
    override val newSide = R.string.side_now

    private var old: ByteArray? = null
    private var working: Working? = null

    override suspend fun compareNow() {
        var before: ByteArray? = null
        if (file.kind != ChangeKind.Created) {
            before = old ?: agents.original(session, turn, file.path)
                ?: return fail(Message(R.string.original_not_kept))
        }
        val working = readWorking() ?: return
        show(before ?: ByteArray(0), working.bytes ?: ByteArray(0), notText = R.string.file_is_binary)
        // Not earlier: what is still on the screen belongs to the versions from before.
        old = before
        this.working = working
    }

    /** Both versions exist and are shown, so that what the user sees is what is put back. */
    private val isShown get() = diff != null && old != null && working?.bytes != null

    override fun actions(change: DiffChange): List<ReviewAction> =
        if (isShown) listOf(ReviewAction(R.string.revert) { revert(change) }) else emptyList()

    override val fileActions: List<ReviewAction>
        get() = listOfNotNull(
            ReviewAction(R.string.revert_file, closes = !isShown, run = ::revertFile).takeIf { file.canRevert },
            ReviewAction(R.string.keep_file, isMain = true, closes = true) { agents.keep(session, turn, file.path) },
        )

    fun revert(change: DiffChange) {
        takeBack(change, old ?: return, working ?: return)
    }

    fun revertFile() {
        val old = old
        val working = working
        if (isShown && old != null && working != null) {
            takeAllBack(old, working)
        } else {
            agents.revert(session, turn, listOf(file))
        }
    }
}
