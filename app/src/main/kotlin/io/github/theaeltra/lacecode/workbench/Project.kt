package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.editor.EditedText
import io.github.theaeltra.lacecode.host.Changes
import io.github.theaeltra.lacecode.host.HostFiles
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostText
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** An open folder. Only for the main thread. */
internal class Project(
    parent: CoroutineScope,
    val root: HostPath,
    files: HostFiles,
    private val storage: ProjectStorage,
    notices: Notices,
    private val disk: CoroutineContext,
    openText: suspend (ByteArray, String) -> EditedText?,
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext.job))

    val name = HostText.display(root.name)
    val editors = Editors(scope, files, storage, notices, disk, openText)
    val explorer = Explorer(scope, files, root, editors, notices)

    init {
        editors.onTabsChanged = explorer::follow
        editors.expanded = { explorer.expanded }
    }

    fun start() {
        scope.launch {
            val session = withContext(disk) { storage.session() }
            explorer.restore(session.expanded)
            editors.restore(session)
        }
    }

    fun onConnected() {
        explorer.onConnected()
        editors.onConnected()
    }

    fun onChanges(changes: Changes) = explorer.changed(changes)

    /** False when unsaved text could not be stored. The project stays open then. */
    suspend fun close(): Boolean {
        if (!editors.flushNow()) return false
        editors.closeAll()
        scope.cancel()
        return true
    }
}
