package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.editor.EditedText
import io.github.theaeltra.lacecode.editor.Snapshot
import io.github.theaeltra.lacecode.host.Expected
import io.github.theaeltra.lacecode.host.FileContent
import io.github.theaeltra.lacecode.host.FileVersion
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostFiles
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.HostText
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The open files of a project: loading, saving, unsaved text, and changes from
 * outside. Only for the main thread. [disk] runs storage calls in order.
 */
internal class Editors(
    private val scope: CoroutineScope,
    private val files: HostFiles,
    private val storage: ProjectStorage,
    private val notices: Notices,
    private val disk: CoroutineContext,
    private val openText: suspend (ByteArray, String) -> EditedText?,
) {
    val open = mutableStateListOf<OpenFile>()

    var active by mutableStateOf<OpenFile?>(null)
        private set

    /** The files used last in this project, the newest first. They may be closed or gone. */
    var recent: List<HostPath> = emptyList()
        private set

    val places = Places()

    /** Waits for the user to say what happens to its unsaved text. */
    var closing by mutableStateOf<OpenFile?>(null)

    /** Called when the tabs or their paths changed. */
    var onTabsChanged: () -> Unit = {}

    /** Called when the text of a file is there. */
    var onLoaded: () -> Unit = {}

    /** Called after every change of a text or its selection. */
    var onEdited: (OpenFile) -> Unit = {}

    var onSaved: (OpenFile) -> Unit = {}

    /** May change the text once more. Saving goes on when this fails or takes too long. */
    var beforeSave: suspend (OpenFile) -> Unit = {}

    /** Stores the scroll position of the visible file in its tab. */
    var capturePlace: () -> Unit = {}

    /** The session also holds things of the explorer. */
    var expanded: () -> Set<HostPath> = { emptySet() }

    /** Until then the stored session is newer than the tabs here. */
    private var isRestored = false
    private var sessionJob: Job? = null
    private var backupFailed = false

    // Tabs

    /** Brings back the tabs. Unsaved text does not need the host for this. */
    suspend fun restore(session: Session) {
        val backups = withContext(disk) { storage.backups() }
        val saved = session.files.map { it.id }.toSet()
        for (file in session.files) {
            open += OpenFile(file.id, file.path, file.preview).also {
                it.anchor = file.anchor
                it.head = file.head
                it.place = file.place
            }
        }
        for (id in backups) restoreText(id, isNew = id !in saved)
        recent = (recent + session.recent).distinct().take(MAX_RECENT)
        isRestored = true
        // The user may have opened a file while the tabs were read.
        active = active ?: open.find { it.id == session.active } ?: open.firstOrNull()
        active?.let(::load)
        onTabsChanged()
    }

    private suspend fun restoreText(id: String, isNew: Boolean) {
        val backup = withContext(disk) { storage.backup(id) } ?: return
        val text = openText(backup.content, backup.path.name) ?: return
        text.markUnsaved()
        val file = if (isNew) OpenFile(id, backup.path, preview = false).also { open += it } else open.first { it.id == id }
        file.path = backup.path
        file.version = backup.version
        file.isPreview = false
        ready(file, text)
        file.isDirty = true
    }

    /** With [keep] false the file takes the place of the last one that was only looked at. */
    fun open(path: HostPath, keep: Boolean) {
        val existing = open.find { it.path == path }
        if (existing != null) {
            if (keep) existing.isPreview = false
            activate(existing)
            return
        }
        val file = OpenFile(UUID.randomUUID().toString(), path, preview = !keep)
        val previous = if (keep) null else open.find { it.isPreview && !it.isDirty }
        if (previous != null) {
            open[open.indexOf(previous)] = file
            release(previous)
        } else {
            open.add(open.indexOf(active) + 1, file)
        }
        activate(file)
        onTabsChanged()
    }

    fun activate(file: OpenFile) {
        capturePlace()
        active = file
        recent = (listOf(file.path) + recent).distinct().take(MAX_RECENT)
        load(file)
        saveSession()
    }

    fun activateNext(step: Int) {
        if (open.isEmpty()) return
        activate(open[Math.floorMod(open.indexOf(active) + step, open.size)])
    }

    fun close(file: OpenFile) {
        if (file.isDirty) {
            activate(file)
            closing = file
        } else {
            closeNow(file)
        }
    }

    /** Throws unsaved text away. */
    fun closeNow(file: OpenFile) {
        val index = open.indexOf(file)
        if (index < 0) return
        if (closing === file) closing = null
        open.removeAt(index)
        if (active === file) {
            active = open.getOrNull(index) ?: open.lastOrNull()
            active?.let(::load)
        }
        release(file)
        saveSession()
        onTabsChanged()
    }

    fun saveAndClose(file: OpenFile) {
        closing = null
        scope.launch { if (save(file) && !file.isDirty) closeNow(file) }
    }

    /** Tabs with unsaved text stay. */
    fun closeSaved() = open.filter { !it.isDirty }.forEach(::closeNow)

    private fun release(file: OpenFile) {
        file.backupJob?.cancel()
        dropBackup(file)
        file.text?.close()
    }

    // Loading

    fun load(file: OpenFile) {
        if (file.content is Content.Ready || file.content == Content.Loading) return
        file.content = Content.Loading
        scope.launch { file.lock.withLock { read(file) } }
    }

    private suspend fun read(file: OpenFile) {
        try {
            val content = files.read(file.path, MAX_SIZE)
            val text = if (isBinary(content.bytes)) null else openText(content.bytes, file.path.name)
            when {
                text == null -> {
                    val reason = if (isBinary(content.bytes)) R.string.file_is_binary else R.string.file_is_not_utf8
                    file.content = Content.Problem(Message(reason), canRetry = false)
                }
                file in open -> {
                    file.version = content.version
                    ready(file, text)
                }
                else -> text.close()
            }
        } catch (error: HostException) {
            file.content = Content.Problem(
                Message(R.string.could_not_open, HostText.display(file.path.name), Message.reason(error)),
                canRetry = true,
            )
        }
    }

    private fun ready(file: OpenFile, text: EditedText) {
        text.select(file.anchor, file.head)
        file.content = Content.Ready(text)
        onLoaded()
    }

    // Changes

    /** After every change of the text or the selection. */
    fun onChanged(file: OpenFile) {
        val text = file.text ?: return
        val dirty = !text.isSaved
        if (file.isDirty != dirty) {
            file.isDirty = dirty
            if (!dirty) dropBackup(file)
        }
        if (dirty) {
            file.isPreview = false
            scheduleBackup(file)
        }
        saveSession()
        onEdited(file)
    }

    /** The text was changed without its view. */
    fun onReplaced(file: OpenFile) {
        file.revision++
        onChanged(file)
    }

    private fun scheduleBackup(file: OpenFile) {
        if (file.backupJob?.isActive == true) return
        if (file.backedUp == file.text?.version) return
        file.backupJob = scope.launch {
            while (file.isDirty && file.backedUp != file.text?.version) {
                delay(BACKUP_DELAY_MS)
                if (!backUp(file)) break
            }
        }
    }

    private suspend fun backUp(file: OpenFile): Boolean {
        val text = file.text ?: return false
        // Taken before the text. An older version leads to a question later,
        // a newer one could overwrite what was saved in between.
        val base = file.version
        val version = text.version
        val snapshot = text.snapshot() ?: return false
        if (!file.isDirty || file !in open) return false
        try {
            withContext(disk) { storage.saveBackup(file.id, Backup(file.path, base, snapshot.bytes)) }
            file.backedUp = version
            backupFailed = false
            return true
        } catch (_: IOException) {
            if (!backupFailed) notices.show(Message(R.string.backup_failed))
            backupFailed = true
            return false
        }
    }

    private fun dropBackup(file: OpenFile) {
        file.backedUp = null
        scope.launch(disk) { storage.deleteBackup(file.id) }
    }

    fun saveSession() {
        if (sessionJob?.isActive == true) return
        sessionJob = scope.launch {
            delay(SESSION_DELAY_MS)
            writeSession()
        }
    }

    private suspend fun writeSession() {
        if (!isRestored) return
        capturePlace()
        val session = Session(
            files = open.map {
                val text = it.text
                SavedFile(it.id, it.path, it.isPreview, text?.anchor ?: it.anchor, text?.head ?: it.head, it.place)
            },
            active = active?.id,
            expanded = expanded(),
            recent = recent,
        )
        try {
            withContext(disk) { storage.save(session) }
        } catch (_: IOException) {
            // The tabs are lost at worst. Unsaved text has its own files.
        }
    }

    /** Android can end the app at any time from now on. */
    fun flush() {
        scope.launch { flushNow() }
    }

    /** True when all unsaved text is in the app storage. */
    suspend fun flushNow(): Boolean {
        open.filter(::needsBackup).forEach { backUp(it) }
        writeSession()
        return open.none(::needsBackup)
    }

    private fun needsBackup(file: OpenFile) = file.isDirty && file.backedUp != file.text?.version

    /** Frees the texts. What is in the app storage stays for the next time. */
    fun closeAll() {
        capturePlace()
        active = null
        for (file in open) {
            file.backupJob?.cancel()
            file.text?.close()
        }
        open.clear()
    }

    // Saving

    /** True when the text as it was at the start is on disk. */
    suspend fun save(file: OpenFile, direct: Boolean = false): Boolean {
        if (file.text?.isSaved == false && file.conflict == null) tidy(file)
        return file.lock.withLock { write(file, direct) }
    }

    private suspend fun tidy(file: OpenFile) {
        try {
            withTimeoutOrNull(TIDY_MS) { beforeSave(file) }
        } catch (_: Exception) {
            // Only the end of the caller may stop saving.
            currentCoroutineContext().ensureActive()
        }
    }

    fun saveSoon(file: OpenFile, direct: Boolean = false) {
        scope.launch { save(file, direct) }
    }

    fun saveAll() = open.filter { it.isDirty }.forEach { saveSoon(it) }

    private suspend fun write(file: OpenFile, direct: Boolean): Boolean {
        val text = file.text ?: return false
        if (text.isSaved && file.conflict == null) return true
        val snapshot = text.snapshot() ?: return false
        file.isSaving = true
        try {
            val version = send(file, snapshot, direct)
            if (version == null) {
                file.conflict = Conflict.Changed
                return false
            }
            file.version = version
            file.conflict = null
            file.onDisk = null
            text.markSaved(snapshot.state)
            onChanged(file)
            onSaved(file)
            return true
        } catch (error: HostException) {
            val name = HostText.display(file.path.name)
            val action = if (error.code == "folder_read_only") {
                NoticeAction(R.string.save_directly) { saveSoon(file, direct = true) }
            } else {
                null
            }
            notices.show(Message(R.string.could_not_save, name, Message.reason(error)), action)
            return false
        } finally {
            file.isSaving = false
        }
    }

    /** Null when the file on disk is a different one. */
    private suspend fun send(file: OpenFile, snapshot: Snapshot, direct: Boolean): FileVersion? {
        val expected = file.version?.let { Expected.Version(it) } ?: Expected.Absent
        try {
            return files.write(file.path, snapshot.bytes, expected, direct)
        } catch (error: HostException) {
            when (error.code) {
                "conflict", "exists" -> Unit
                // Someone deleted it. Saving means the user wants it back.
                "not_found" if expected != Expected.Absent ->
                    return files.write(file.path, snapshot.bytes, Expected.Absent, direct)
                else -> throw error
            }
        }
        val onDisk = files.version(file.path)
        // An earlier save arrived although its answer was lost.
        if (onDisk == versionOf(snapshot.bytes)) return onDisk
        file.onDisk = onDisk
        return null
    }

    private suspend fun versionOf(bytes: ByteArray) = withContext(Dispatchers.Default) {
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
        FileVersion(bytes.size.toLong(), hash.joinToString("") { "%02x".format(it.toInt() and 0xFF) })
    }

    // Changes from outside

    /** Reads the file to compare it with its text. A conflict is found and marked on the way. */
    suspend fun readDisk(file: OpenFile, limit: Long): FileContent = file.lock.withLock {
        check(file)
        files.read(file.path, limit)
    }

    /** Overwrites the version on disk the user was told about or has [seen], not a newer one. */
    fun keepMine(file: OpenFile, seen: FileVersion? = null) {
        scope.launch {
            file.lock.withLock {
                file.version = seen ?: file.onDisk
                write(file, direct = false)
            }
        }
    }

    /** Undo brings the own text back. */
    fun useDisk(file: OpenFile) {
        scope.launch {
            file.lock.withLock {
                try {
                    if (!reload(file) { true }) notices.show(Message(R.string.disk_is_not_text))
                } catch (error: HostException) {
                    val name = HostText.display(file.path.name)
                    notices.show(Message(R.string.could_not_open, name, Message.reason(error)))
                }
            }
        }
    }

    /** False when the content on disk is not text. */
    private suspend fun reload(file: OpenFile, isWanted: (EditedText) -> Boolean): Boolean {
        val text = file.text ?: return false
        val content = files.read(file.path, MAX_SIZE)
        if (!isWanted(text) || isBinary(content.bytes) || !text.reload(content.bytes, saved = true)) return false
        file.version = content.version
        file.onDisk = null
        file.conflict = null
        file.revision++
        onChanged(file)
        return true
    }

    /** These paths may have changed. Null means anything may have. */
    fun check(paths: List<HostPath>?) {
        for (file in open) {
            if (file.text == null) continue
            if (paths == null || paths.any { file.path.isIn(it) }) {
                scope.launch { file.lock.withLock { check(file) } }
            }
        }
    }

    private suspend fun check(file: OpenFile) {
        val text = file.text ?: return
        if (file !in open) return
        val onDisk = try {
            files.version(file.path)
        } catch (error: HostException) {
            if (error.code == "not_found" && file.version != null) markDeleted(file)
            return
        }
        if (onDisk == file.version) {
            file.conflict = null
            return
        }
        try {
            if (text.isSaved && reload(file) { it.isSaved }) return
        } catch (error: HostException) {
            if (error.code == "disconnected") return
        }
        val snapshot = text.snapshot() ?: return
        if (onDisk == versionOf(snapshot.bytes)) {
            // The app ended after a save, before it could forget the unsaved text.
            file.version = onDisk
            file.onDisk = null
            file.conflict = null
            text.markSaved(snapshot.state)
            onChanged(file)
            return
        }
        file.onDisk = onDisk
        file.conflict = Conflict.Changed
    }

    /** The text may now exist only here. */
    private fun markDeleted(file: OpenFile) {
        file.onDisk = null
        file.conflict = Conflict.Deleted
        file.text?.markUnsaved()
        onChanged(file)
    }

    /** After a new connection. */
    fun onConnected() {
        check(null)
        for (file in open) {
            val problem = file.content as? Content.Problem ?: continue
            if (problem.canRetry && file === active) load(file) else if (problem.canRetry) file.content = Content.Waiting
        }
    }

    // Moving and deleting

    /** Runs [action] while nothing reads or saves the open files in [paths]. */
    suspend fun <T> whileIdle(paths: List<HostPath>, action: suspend () -> T): T {
        val locks = open.filter { file -> paths.any { file.path.isIn(it) } }.sortedBy { it.id }.map { it.lock }
        val held = mutableListOf<Mutex>()
        try {
            for (lock in locks) {
                lock.lock()
                held += lock
            }
            return action()
        } finally {
            held.forEach { it.unlock() }
        }
    }

    fun onMoved(from: HostPath, to: HostPath) {
        // What was there before was replaced.
        open.filter { it.path.isIn(to) && !it.path.isIn(from) && !it.isDirty }.forEach(::closeNow)
        recent = recent.map { it.moved(from, to) }.distinct()
        places.onMoved(from, to)
        for (file in open.filter { it.path.isIn(from) }) {
            file.path = file.path.moved(from, to)
            // The unsaved text names its file.
            file.backedUp = null
            if (file.isDirty) scheduleBackup(file)
        }
        saveSession()
        onTabsChanged()
    }

    fun onDeleted(path: HostPath) {
        recent = recent.filter { !it.isIn(path) }
        places.onDeleted(path)
        for (file in open.filter { it.path.isIn(path) }) if (file.isDirty) markDeleted(file) else closeNow(file)
    }

    companion object {
        const val MAX_SIZE = 20L * 1024 * 1024
        private const val BACKUP_DELAY_MS = 700L
        private const val SESSION_DELAY_MS = 1_000L
        private const val TIDY_MS = 4_000L
        private const val MAX_RECENT = 50

        /** The same test as Git: a zero byte near the start. */
        fun isBinary(bytes: ByteArray) = (0 until minOf(bytes.size, 8_000)).any { bytes[it] == 0.toByte() }
    }
}
