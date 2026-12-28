package io.github.theaeltra.lacecode.workbench

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostFiles
import io.github.theaeltra.lacecode.host.HostPath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Picks a folder anywhere in Termux. Only for the main thread. */
internal class FolderBrowser(
    private val scope: CoroutineScope,
    private val files: HostFiles,
    val home: HostPath,
    @StringRes val title: Int,
    @StringRes val confirm: Int,
    /** Creates the folder to pick instead of picking the one that is shown. */
    private val isNewProject: Boolean = false,
    private val onPick: (HostPath) -> Unit,
) {
    var path by mutableStateOf(home)
        private set
    var contents by mutableStateOf<Contents>(Contents.Loading)
        private set
    var input by mutableStateOf<NameInput?>(null)
        private set

    val shared = home.child("storage").child("shared")
    val projects = home.child("projects")

    private var loading: Job? = null

    /** Shows the first folder of [places] that exists. */
    fun start(places: List<HostPath>) {
        loading = scope.launch {
            for (place in places) {
                try {
                    show(place)
                    return@launch
                } catch (error: HostException) {
                    contents = Contents.Failed(Message.reason(error))
                    if (error.code == "disconnected") return@launch
                }
            }
        }
    }

    private suspend fun show(folder: HostPath) {
        val listing = files.list(folder)
        path = listing.path
        contents = Contents.Loaded(listing.entries, listing.truncated)
    }

    fun go(folder: HostPath) {
        loading?.cancel()
        input = null
        loading = scope.launch {
            try {
                show(folder)
            } catch (error: HostException) {
                path = folder
                val isMissingStorage = folder == shared && error.code == "not_found"
                contents = Contents.Failed(
                    if (isMissingStorage) Message(R.string.no_shared_storage) else Message.reason(error),
                )
            }
        }
    }

    fun refresh() = go(path)

    fun leave() {
        loading?.cancel()
    }

    /** False at the top. */
    fun goUp(): Boolean {
        go(path.parent ?: return false)
        return true
    }

    /** From the top down. */
    fun parts(): List<HostPath> = generateSequence(path) { it.parent }.toList().asReversed()

    fun choose() {
        if (isNewProject) input = NameInput(NameKind.NewProject, path, isFolder = true) else onPick(path)
    }

    fun startNewFolder() {
        input = NameInput(NameKind.NewFolder, path, isFolder = true)
    }

    fun cancelInput() {
        input = null
    }

    fun submitInput() {
        val input = input ?: return
        if (input.isBusy) return
        val siblings = (contents as? Contents.Loaded)?.entries.orEmpty().map { it.name }
        val problem = checkName(input.text.text, siblings, isRename = false)
        if (problem != null) {
            input.error = Message(problem)
            return
        }
        input.isBusy = true
        scope.launch {
            try {
                val folder = input.parent.child(input.text.text)
                files.createFolder(folder)
                if (input.kind == NameKind.NewProject) onPick(folder) else go(folder)
            } catch (error: HostException) {
                input.error = Message.reason(error)
                input.isBusy = false
            }
        }
    }
}
