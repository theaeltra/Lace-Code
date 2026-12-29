package io.github.theaeltra.lacecode.workbench

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.core.content.FileProvider
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.editor.EditorDocument
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostText
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Screens of Android that need an activity. Their answers come back through [Transfers]. */
internal interface SystemScreens {
    fun pickFiles()

    fun pickImages()

    fun pickExtension()

    fun pickFolder()

    fun createFile(name: String)

    fun openLink(url: String)

    fun askNotifications()

    fun share(intent: Intent)
}

/** A running import or export. */
internal class Transfer(val label: Int) {
    val bytes = AtomicLong()

    /** What the program that does the work says. Shown instead of the label. */
    var note by mutableStateOf<String?>(null)
    var canCancel by mutableStateOf(true)
    var job: Job? = null
}

/** Asks which files of the folders in [paths] to pack. */
internal class ExportQuestion(val paths: List<HostPath>, val isShare: Boolean)

/** Moves files between a project and other apps. Only for the main thread. */
internal class Transfers(
    private val context: Context,
    private val scope: CoroutineScope,
    private val workbench: Workbench,
) {
    var system: SystemScreens? = null
    var current by mutableStateOf<Transfer?>(null)
        private set
    var question by mutableStateOf<ExportQuestion?>(null)

    /** What the open picker is for. Lost when the process dies behind the picker. */
    private var target: HostPath? = null
    private var outgoing: Outgoing? = null

    private class Outgoing(val paths: List<HostPath>, val isZip: Boolean, val skipIgnored: Boolean, val name: String)

    private val files get() = workbench.host.files
    private val notices get() = workbench.notices
    private val resolver get() = context.contentResolver

    private fun start(label: Int, work: suspend (Transfer) -> Unit) {
        if (current != null) {
            notices.show(Message(R.string.transfer_is_running))
            return
        }
        val transfer = Transfer(label)
        current = transfer
        transfer.job = scope.launch {
            try {
                work(transfer)
            } finally {
                current = null
            }
        }
    }

    /** Copies a project from shared storage to `~/projects` and opens the copy. The original stays. */
    fun copyToTermux(root: HostPath) {
        val projects = workbench.state.home?.child("projects") ?: return
        start(R.string.copying_project) {
            if (!saveOpenFiles(listOf(root))) return@start
            try {
                val copy = files.copyInto(projects, root)
                workbench.openFolder(copy)
                notices.show(Message(R.string.project_copied, copy.display(workbench.state.home)))
            } catch (error: HostException) {
                notices.show(Message(R.string.copy_stopped, Message.reason(error)))
            }
        }
    }

    /** Puts a copy of the repository at [address] into [folder] and opens it. */
    fun clone(address: String, folder: HostPath) {
        val name = repositoryName(address) ?: return
        start(R.string.cloning) { transfer ->
            try {
                val path = workbench.host.git.clone(address, folder.child(name)) { transfer.note = it }
                workbench.openFolder(path)
            } catch (error: HostException) {
                notices.show(
                    if (error.code == "credentials_needed") {
                        Message(R.string.clone_needs_sign_in)
                    } else {
                        Message(R.string.clone_stopped, SourceControl.explain(error))
                    },
                )
            }
        }
    }

    // Import

    fun importFiles(folder: HostPath) {
        target = folder
        system?.pickFiles()
    }

    fun importFolder(folder: HostPath) {
        target = folder
        system?.pickFolder()
    }

    fun onFilesPicked(uris: List<Uri>) {
        if (uris.isNotEmpty()) onPicked { uris.map { sharedFile(resolver, it) } } else target = null
    }

    fun onFolderPicked(tree: Uri?) {
        if (tree != null) onPicked { listOf(pickedFolder(resolver, tree)) } else target = null
    }

    private fun onPicked(read: () -> List<ImportItem>) {
        val folder = target
        target = null
        val explorer = workbench.project?.explorer
        if (folder != null && explorer != null) bringIn(explorer, folder, read) else receive(read)
    }

    fun onShared(uris: List<Uri>, text: String?, title: String?) {
        when {
            uris.isNotEmpty() -> receive { uris.map { sharedFile(resolver, it) } }
            !text.isNullOrEmpty() -> receive { listOf(SharedText(text, title)) }
        }
    }

    /** Asks for a folder first. The app may have just started, so this waits for the connection. */
    private fun receive(read: () -> List<ImportItem>) {
        scope.launch {
            snapshotFlow { workbench.isLoaded && workbench.isConnected && workbench.state.home != null }.first { it }
            workbench.page = Page.Main
            workbench.askForFolder(R.string.import_to, R.string.import_here) { folder ->
                scope.launch {
                    if (workbench.project == null && !workbench.open(folder)) return@launch
                    workbench.project?.let { bringIn(it.explorer, folder, read) }
                }
            }
        }
    }

    private fun bringIn(explorer: Explorer, folder: HostPath, read: () -> List<ImportItem>) =
        start(R.string.importing) { transfer ->
            var staging: HostPath? = null
            try {
                val items = withContext(Dispatchers.IO) { read() }
                val own = files.stage()
                staging = own
                val staged = files.stageItems(own, items, transfer.bytes)
                transfer.canCancel = false
                withContext(NonCancellable) {
                    val problem = staged.failed.firstOrNull()?.let { Message(R.string.could_not_read, it) }
                    explorer.adopt(staged.items, folder, problem)
                }
            } catch (error: HostException) {
                notices.show(Message(R.string.import_stopped, Message.reason(error)))
            } catch (_: IOException) {
                notices.show(Message(R.string.import_stopped, Message(R.string.reason_android)))
            } finally {
                staging?.let {
                    withContext(NonCancellable) {
                        try {
                            files.unstage(it)
                        } catch (_: HostException) {
                            // The host removes it when the connection ends.
                        }
                    }
                }
            }
        }

    // Export

    fun export(paths: List<HostPath>) = prepare(paths, isShare = false)

    fun share(paths: List<HostPath>) = prepare(paths, isShare = true)

    private fun prepare(paths: List<HostPath>, isShare: Boolean) {
        val explorer = workbench.project?.explorer ?: return
        if (paths.isEmpty()) return
        if (current != null) {
            notices.show(Message(R.string.transfer_is_running))
        } else if (paths.any(explorer::isFolder)) {
            question = ExportQuestion(paths, isShare)
        } else {
            begin(paths, isShare, isZip = !isShare && paths.size > 1, skipIgnored = false)
        }
    }

    fun answer(question: ExportQuestion, skipIgnored: Boolean) {
        this.question = null
        begin(question.paths, question.isShare, isZip = true, skipIgnored)
    }

    private fun begin(paths: List<HostPath>, isShare: Boolean, isZip: Boolean, skipIgnored: Boolean) {
        scope.launch {
            if (!saveOpenFiles(paths)) return@launch
            val first = paths.first()
            val source = if (paths.size == 1) first else first.parent ?: first
            val name = importName(HostText.display(source.name)) + if (isZip) ".zip" else ""
            val request = Outgoing(paths, isZip, skipIgnored, name)
            if (isShare) {
                share(request)
            } else {
                outgoing = request
                system?.createFile(name)
            }
        }
    }

    /** Files leave as they are on disk. */
    private suspend fun saveOpenFiles(paths: List<HostPath>): Boolean {
        val editors = workbench.project?.editors ?: return true
        return editors.open
            .filter { file -> file.isDirty && paths.any { file.path.isIn(it) } }
            .all { editors.save(it) }
    }

    fun onFileCreated(uri: Uri?) {
        val request = outgoing
        outgoing = null
        if (uri == null) return
        if (request == null) {
            notices.show(Message(R.string.export_stopped, Message(R.string.reason_restarted)))
            scope.launch { deleteIfEmpty(uri) }
            return
        }
        start(R.string.exporting) { transfer ->
            var isOpen = false
            var isDone = false
            try {
                val output = withContext(Dispatchers.IO) {
                    // Without "t", a longer file that is replaced keeps its end.
                    asking { resolver.openOutputStream(uri, "wt") } ?: throw IOException("the provider refused")
                }
                isOpen = true
                val skipped = output.closing { fetch(request, output, transfer) }
                isDone = true
                notices.show(
                    if (skipped > 0) {
                        Message(R.string.exported_without, request.name, skipped)
                    } else {
                        Message(R.string.exported, request.name)
                    },
                )
            } catch (error: HostException) {
                notices.show(Message(R.string.export_stopped, Message.reason(error)))
            } catch (_: IOException) {
                notices.show(Message(R.string.export_stopped, Message(R.string.reason_android)))
            } finally {
                if (!isDone) withContext(NonCancellable) { if (isOpen) delete(uri) else deleteIfEmpty(uri) }
            }
        }
    }

    private fun share(request: Outgoing) = start(R.string.preparing_share) { transfer ->
        val folder = File(context.cacheDir, "shared/${UUID.randomUUID()}")
        var isDone = false
        try {
            withContext(Dispatchers.IO) { makeSharedFolder(folder) }
            val sources = if (request.isZip) listOf(null) else request.paths
            val names = uniqueNames(sources.map { if (it == null) request.name else importName(HostText.display(it.name)) })
            var skipped = 0
            val shared = sources.zip(names) { source, name ->
                val file = File(folder, name)
                val output = withContext(Dispatchers.IO) { file.outputStream() }
                val part = if (source == null) request else Outgoing(listOf(source), isZip = false, skipIgnored = false, name)
                skipped += output.closing { fetch(part, output, transfer) }
                file
            }
            isDone = true
            if (skipped > 0) notices.show(Message(R.string.exported_without, request.name, skipped))
            system?.share(shareIntent(shared))
        } catch (error: HostException) {
            notices.show(Message(R.string.share_stopped, Message.reason(error)))
        } catch (_: IOException) {
            notices.show(Message(R.string.share_stopped, Message(R.string.reason_android)))
        } finally {
            if (!isDone) withContext(NonCancellable + Dispatchers.IO) { folder.deleteRecursively() }
        }
    }

    /** Returns how many items were left out because they could not be read. */
    private suspend fun fetch(request: Outgoing, output: OutputStream, transfer: Transfer): Int {
        val sink = { content: ByteArray ->
            asking { output.write(content) }
            transfer.bytes.addAndGet(content.size.toLong())
            Unit
        }
        if (request.isZip) return files.archive(request.paths, request.skipIgnored, sink)
        files.download(request.paths.first(), sink)
        return 0
    }

    /** Closing can write the rest, so it is work as well, and its failure counts. */
    private suspend fun <T> OutputStream.closing(work: suspend () -> T): T {
        val result = try {
            work()
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                try {
                    asking { close() }
                } catch (_: IOException) {
                    // The first error says more.
                }
            }
            throw error
        }
        withContext(NonCancellable + Dispatchers.IO) { asking { close() } }
        return result
    }

    private suspend fun delete(uri: Uri) = withContext(Dispatchers.IO) {
        try {
            asking { DocumentsContract.deleteDocument(resolver, uri) }
        } catch (_: IOException) {
            // Not every provider can delete.
        }
    }

    /** The picker made it for this export, unless the user chose to replace a file. */
    private suspend fun deleteIfEmpty(uri: Uri) {
        val isEmpty = withContext(Dispatchers.IO) {
            try {
                asking { resolver.openInputStream(uri)?.use { it.read() == -1 } } == true
            } catch (_: IOException) {
                false
            }
        }
        if (isEmpty) delete(uri)
    }

    /** The receiving app reads the files at some later time, so they stay for a day. */
    private fun makeSharedFolder(folder: File) {
        val old = System.currentTimeMillis() - DAY_MS
        folder.parentFile?.listFiles()?.filter { it.lastModified() < old }?.forEach { it.deleteRecursively() }
        if (!folder.mkdirs()) throw IOException("no folder for shared files")
    }

    private fun shareIntent(files: List<File>): Intent {
        val uris = files.map { FileProvider.getUriForFile(context, "${context.packageName}.files", it) }
        val types = files.map { mimeType(it.name) }.toSet()
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris.first())
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        }
        intent.type = types.singleOrNull() ?: "*/*"
        intent.clipData = ClipData.newRawUri(null, uris.first()).apply {
            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
        return intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun mimeType(name: String): String {
        if (EditorDocument.languageName(name) != null) return "text/plain"
        val extension = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
    }

    private companion object {
        const val DAY_MS = 24 * 60 * 60 * 1000L
    }
}
