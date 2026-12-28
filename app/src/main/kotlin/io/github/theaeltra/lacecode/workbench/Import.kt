package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.host.HostFiles
import io.github.theaeltra.lacecode.host.HostPath
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Something another app offers. Both functions block and throw [IOException]. */
internal interface ImportItem {
    /** Untrusted. Use [importName]. */
    val name: String
    val isFolder: Boolean

    fun children(): List<ImportItem>

    fun open(): InputStream
}

/** The imported [items], still in their private folder, and the names of those that could not be read. */
internal class Staged(val items: List<HostPath>, val failed: List<String>)

private const val PARALLEL = 4
private const val MAX_NAME_BYTES = 255

/** An ending longer than this is part of the name. */
private const val MAX_EXTENSION = 20

/** A name that is safe as one part of a path. */
internal fun importName(raw: String): String {
    // Encoding replaces halves of surrogate pairs, which stand for raw bytes in a HostPath.
    val clean = raw.map { if (it == '/' || it.isISOControl()) '_' else it }
        .joinToString("")
        .encodeToByteArray()
        .decodeToString()
        .trim()
    return if (clean.isEmpty() || clean == "." || clean == "..") "file" else fit(clean, "")
}

/** Some providers allow the same name twice in a folder. */
internal fun uniqueNames(names: List<String>): List<String> {
    val taken = names.toMutableSet()
    val used = mutableSetOf<String>()
    return names.map { name ->
        var candidate = name
        var number = 2
        while (!used.add(candidate)) {
            do {
                candidate = fit(name, " ${number++}")
            } while (candidate in taken)
        }
        candidate
    }
}

/** Adds [suffix] before the ending and shortens the part before it to what file systems accept. */
private fun fit(name: String, suffix: String): String {
    val dot = name.lastIndexOf('.').takeIf { it > 0 && name.length - it <= MAX_EXTENSION } ?: name.length
    val ending = suffix + name.substring(dot)
    var stem = name.substring(0, dot)
    while ((stem + ending).encodeToByteArray().size > MAX_NAME_BYTES) {
        stem = stem.dropLast(if (stem.last().isLowSurrogate()) 2 else 1)
    }
    return stem + ending
}

/**
 * Sends [items] into the private [folder], each in a folder of its own so that equal names do not meet. An item that
 * cannot be read completely is left out. Throws `HostException` when the host refuses something.
 */
internal suspend fun HostFiles.stageItems(folder: HostPath, items: List<ImportItem>, bytes: AtomicLong): Staged {
    val turns = Semaphore(PARALLEL)
    val names = items.map { importName(it.name) }
    val isComplete = coroutineScope {
        items.mapIndexed { index, item ->
            async {
                val own = folder.child(index.toString())
                createFolder(own)
                try {
                    stage(own.child(names[index]), item, turns, bytes)
                    true
                } catch (_: IOException) {
                    false
                }
            }
        }.awaitAll()
    }
    val (complete, failed) = names.indices.partition { isComplete[it] }
    return Staged(
        items = complete.map { folder.child(it.toString()).child(names[it]) },
        failed = failed.map { names[it] },
    )
}

private suspend fun HostFiles.stage(path: HostPath, item: ImportItem, turns: Semaphore, bytes: AtomicLong) {
    if (!item.isFolder) {
        turns.withPermit { upload(path, item::open) { bytes.addAndGet(it.toLong()) } }
        return
    }
    val children = turns.withPermit {
        createFolder(path)
        withContext(Dispatchers.IO) { item.children() }
    }
    val names = uniqueNames(children.map { importName(it.name) })
    coroutineScope {
        children.forEachIndexed { index, child ->
            launch { stage(path.child(names[index]), child, turns, bytes) }
        }
    }
}
