package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.editor.EditedText
import io.github.theaeltra.lacecode.editor.SearchQuery
import io.github.theaeltra.lacecode.editor.Snapshot
import io.github.theaeltra.lacecode.editor.TextMatch
import io.github.theaeltra.lacecode.editor.TextMatches
import io.github.theaeltra.lacecode.host.Expected
import io.github.theaeltra.lacecode.host.FileContent
import io.github.theaeltra.lacecode.host.FileVersion
import io.github.theaeltra.lacecode.host.FolderEntry
import io.github.theaeltra.lacecode.host.FolderListing
import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostFiles
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.Moved
import io.github.theaeltra.lacecode.host.OnConflict
import java.io.InputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/** Waits for work that other coroutines do. */
internal suspend fun until(condition: () -> Boolean) = withTimeout(5_000) {
    while (!condition()) delay(5)
}

internal fun versionOf(bytes: ByteArray): FileVersion {
    val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
    return FileVersion(bytes.size.toLong(), hash.joinToString("") { "%02x".format(it.toInt() and 0xFF) })
}

internal class FakeText(content: ByteArray) : EditedText {
    var text = String(content)
        private set
    var isClosed = false
        private set
    private var saved = 0L
    override var version = 0L
        private set
    override var anchor = 0
        private set
    override var head = 0
        private set
    override val isSaved get() = version == saved

    fun type(added: String) {
        text += added
        version++
    }

    override fun select(anchor: Int, head: Int) {
        this.anchor = anchor
        this.head = head
    }

    override suspend fun snapshot() = if (isClosed) null else Snapshot(text.toByteArray(), version)

    override fun markSaved(state: Long) {
        saved = state
    }

    override fun reload(content: ByteArray, saved: Boolean): Boolean {
        before = text
        text = String(content)
        version++
        if (saved) this.saved = version
        return true
    }

    private var before = text

    private fun pattern(query: SearchQuery) = Regex.fromLiteral(query.text)

    override suspend fun list(query: SearchQuery, replacement: String) = TextMatches(
        version,
        pattern(query).findAll(text).toList().mapIndexed { number, found ->
            TextMatch(number, 1, found.range.first + 1, text, found.range.first, found.range.last + 1, replacement)
        },
    )

    override fun replace(query: SearchQuery, replacement: String, version: Long, only: List<Int>): Boolean {
        if (version != this.version) return false
        before = text
        var number = 0
        text = pattern(query).replace(text) { if (number++ in only) replacement else it.value }
        this.version++
        return true
    }

    override fun takeLines(
        version: Long,
        first: Int,
        end: Int,
        source: ByteArray,
        sourceFirst: Int,
        sourceEnd: Int,
    ): Boolean {
        if (version != this.version) return false
        before = text
        val lines = text.lines()
        text = (lines.take(first) + String(source).lines().subList(sourceFirst, sourceEnd) + lines.drop(end))
            .joinToString("\n")
        this.version++
        return true
    }

    override fun undo() {
        text = before
        version++
    }

    /** What the text was compared with, in order. */
    val comparisons = mutableListOf<String?>()

    override suspend fun showChanges(base: ByteArray?) {
        comparisons += base?.decodeToString()
    }

    private var told: String? = null

    /** As five numbers each. */
    var marks = IntArray(0)

    /** One change that replaces the whole text stands for all edits. */
    override fun takeChanges(): JSONObject? {
        val before = told
        told = text
        val answer = JSONObject().put("version", version)
        if (before == null) return answer.put("text", text)
        val changes = JSONArray()
        if (before != text) changes.put(JSONObject().put("range", JSONObject()).put("text", text))
        return answer.put("changes", changes)
    }

    override fun forgetChanges() {
        told = null
    }

    override fun showProblems(version: Long, problems: IntArray): Boolean {
        if (version != this.version) return false
        marks = problems
        return true
    }

    override fun problems() = IntArray(marks.size) { if (it % 5 == 0) it / 5 else marks[it - 1] }

    /** Knows edits in the first line only. */
    override fun applyEdits(version: Long, edits: JSONArray): Boolean {
        if (version != this.version) return false
        before = text
        for (index in edits.length() - 1 downTo 0) {
            val edit = edits.getJSONObject(index)
            val range = edit.getJSONObject("range")
            val start = range.getJSONObject("start").getInt("character")
            text = text.replaceRange(start, range.getJSONObject("end").getInt("character"), edit.getString("newText"))
        }
        this.version++
        return true
    }

    override fun close() {
        isClosed = true
    }
}

/** Files in memory, with the rules of the host for versions and conflicts. */
internal class FakeFiles : HostFiles {
    val content = sortedMapOf<String, ByteArray>()
    val folders = sortedSetOf("/p")
    private val trash = mutableMapOf<String, Pair<HostPath, Map<String, ByteArray>>>()

    /** The error for everything, such as `disconnected`. */
    var failure: String? = null

    /** The error for saving only. */
    var saveFailure: String? = null

    /** Lets a save reach the disk and then loses its answer. */
    var losesAnswer = false

    var writes = 0
        private set

    operator fun set(path: String, text: String) {
        content[path] = text.toByteArray()
    }

    operator fun get(path: String) = content[path]?.let { String(it) }

    private fun fail(code: String): Nothing = throw HostException(code, code)

    private fun check() {
        failure?.let { fail(it) }
    }

    override suspend fun list(path: HostPath): FolderListing {
        check()
        if (path.text !in folders) fail("not_found")
        fun names(paths: Collection<String>) = paths.map { HostPath(it) }.filter { it.parent == path }.map { it.name }
        val entries = names(folders).map { FolderEntry(it, isFolder = true) } +
            names(content.keys).map { FolderEntry(it, isFolder = false) }
        return FolderListing(path, entries, truncated = false)
    }

    override suspend fun isFile(path: HostPath): Boolean {
        check()
        return path.text in content
    }

    override suspend fun version(path: HostPath): FileVersion {
        check()
        return versionOf(content[path.text] ?: fail("not_found"))
    }

    override suspend fun read(path: HostPath, limit: Long): FileContent {
        check()
        val bytes = content[path.text] ?: fail("not_found")
        return FileContent(bytes, versionOf(bytes), writable = true)
    }

    override suspend fun write(path: HostPath, content: ByteArray, expected: Expected, direct: Boolean): FileVersion {
        check()
        saveFailure?.let { if (it != "folder_read_only" || !direct) fail(it) }
        val current = this.content[path.text]
        when (expected) {
            is Expected.Version -> {
                if (current == null) fail("not_found")
                if (versionOf(current) != expected.version) fail("conflict")
            }
            Expected.Absent -> if (current != null) fail("exists")
        }
        this.content[path.text] = content
        writes++
        if (losesAnswer) {
            losesAnswer = false
            fail("disconnected")
        }
        return versionOf(content)
    }

    override suspend fun create(path: HostPath) {
        check()
        if (path.text in content) fail("exists")
        content[path.text] = ByteArray(0)
    }

    override suspend fun createFolder(path: HostPath) {
        check()
        if (!folders.add(path.text)) fail("exists")
    }

    override suspend fun rename(from: HostPath, to: HostPath, onConflict: OnConflict): Moved {
        check()
        val target = freeName(to, onConflict)
        val replaced = clear(target, onConflict)
        for ((path, bytes) in take(from)) content[HostPath(path).moved(from, target).text] = bytes
        val moving = folders.filter { HostPath(it).isIn(from) }
        folders.removeAll(moving.toSet())
        moving.forEach { folders += HostPath(it).moved(from, target).text }
        return Moved(target, replaced)
    }

    override suspend fun copy(from: HostPath, to: HostPath, onConflict: OnConflict): Moved {
        check()
        val target = freeName(to, onConflict)
        val replaced = clear(target, onConflict)
        val copied = content.filterKeys { HostPath(it).isIn(from) }
        val copiedFolders = folders.filter { HostPath(it).isIn(from) }
        if (copied.isEmpty() && copiedFolders.isEmpty()) fail("not_found")
        copied.forEach { (path, bytes) -> content[HostPath(path).moved(from, target).text] = bytes }
        folders += copiedFolders.map { HostPath(it).moved(from, target).text }
        return Moved(target, replaced)
    }

    private fun freeName(path: HostPath, onConflict: OnConflict): HostPath {
        val isTaken = path.text in content || path.text in folders
        return if (isTaken && onConflict == OnConflict.KeepBoth) HostPath("${path.text} copy") else path
    }

    private fun clear(path: HostPath, onConflict: OnConflict): String? {
        if (path.text !in content) return null
        if (onConflict == OnConflict.Fail) fail("exists")
        return throwAway(path)
    }

    private fun take(path: HostPath): Map<String, ByteArray> {
        val taken = content.filterKeys { HostPath(it).isIn(path) }
        if (taken.isEmpty() && path.text !in folders) fail("not_found")
        taken.keys.forEach { content.remove(it) }
        return taken
    }

    private fun throwAway(path: HostPath): String {
        val id = "trash-${trash.size}"
        trash[id] = path to take(path)
        return id
    }

    override suspend fun trash(path: HostPath): String {
        check()
        return throwAway(path)
    }

    override suspend fun restore(id: String): HostPath {
        check()
        val (path, files) = trash.remove(id) ?: fail("not_found")
        content.putAll(files)
        return path
    }

    override suspend fun watch(folders: List<HostPath>) = check()

    override suspend fun stage(): HostPath {
        check()
        folders += "/stage"
        return HostPath("/stage")
    }

    override suspend fun unstage(path: HostPath) {
        check()
        content.keys.removeAll { HostPath(it).isIn(path) }
        folders.removeAll { HostPath(it).isIn(path) }
    }

    override suspend fun upload(path: HostPath, open: () -> InputStream, onSent: (Int) -> Unit) {
        check()
        saveFailure?.let { fail(it) }
        val bytes = open().use { it.readBytes() }
        if (path.text in content) fail("exists")
        if (path.parent?.text !in folders) fail("not_found")
        content[path.text] = bytes
        onSent(bytes.size)
    }

    override suspend fun download(path: HostPath, sink: (ByteArray) -> Unit) {
        check()
        sink(content[path.text] ?: fail("not_found"))
    }

    override suspend fun archive(paths: List<HostPath>, skipIgnored: Boolean, sink: (ByteArray) -> Unit): Int {
        check()
        sink(ByteArray(1))
        return 0
    }
}

/** Not a cipher, but the content is not readable, and another key cannot open it. */
internal class FakeSeal(private val key: Int) : Seal {
    var isBroken = false

    override fun close(content: ByteArray): ByteArray {
        if (isBroken) throw GeneralSecurityException()
        return byteArrayOf(key.toByte()) + content.map { (it.toInt() xor key).toByte() }
    }

    override fun open(sealed: ByteArray): ByteArray {
        if (sealed[0] != key.toByte()) throw GeneralSecurityException()
        return ByteArray(sealed.size - 1) { (sealed[it + 1].toInt() xor key).toByte() }
    }
}
