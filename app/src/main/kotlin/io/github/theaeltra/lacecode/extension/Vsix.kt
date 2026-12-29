package io.github.theaeltra.lacecode.extension

import java.io.File
import java.io.InputStream
import java.util.zip.ZipException
import java.util.zip.ZipFile

private const val ROOT = "extension/"
private const val MAX_ENTRIES = 10_000
private const val MAX_FILE = 20L * 1024 * 1024
private const val MAX_TOTAL = 100L * 1024 * 1024

/** Programs. Lace never runs them, so they are not even written. */
private val CODE = setOf("js", "mjs", "cjs", "ts", "mts", "cts", "map", "wasm", "node", "so", "dll", "dylib", "exe")

/**
 * Unpacks the files of an extension into [folder], which must be new and empty.
 *
 * The archive comes from a stranger. Sizes are counted while writing, because the ones it states can be wrong, and
 * every entry becomes a regular file, so that a link in it leads nowhere.
 */
internal fun unpack(archive: File, folder: File): Manifest = try {
    ZipFile(archive).use { zip ->
        if (zip.size() > MAX_ENTRIES) throw ExtensionProblem(Flaw.TooLarge)
        val seen = HashSet<String>()
        var left = MAX_TOTAL
        for (entry in zip.entries()) {
            val name = checkedName(entry.name)
            // Shared storage and some systems ignore case.
            if (!entry.isDirectory && !seen.add(name.lowercase())) throw ExtensionProblem(Flaw.Unsafe)
            if (entry.isDirectory || !name.startsWith(ROOT) || !isWanted(name)) continue
            val file = File(folder, name.removePrefix(ROOT))
            if (!file.canonicalPath.startsWith(folder.canonicalPath + File.separator)) throw ExtensionProblem(Flaw.Unsafe)
            file.parentFile?.mkdirs()
            left -= zip.getInputStream(entry).use { copy(it, file, minOf(left, MAX_FILE)) }
        }
    }
    manifestIn(folder)
} catch (_: ZipException) {
    throw ExtensionProblem(Flaw.Broken)
} catch (_: IllegalArgumentException) {
    // Names that are not valid text.
    throw ExtensionProblem(Flaw.Broken)
}

/** Reads the manifest of an unpacked extension. */
internal fun manifestIn(folder: File): Manifest {
    val manifest = File(folder, "package.json")
    if (!manifest.isFile) throw ExtensionProblem(Flaw.Broken)
    return readManifest(readText(manifest), File(folder, "package.nls.json").takeIf { it.isFile }?.let(::readText))
}

private const val MAX_TEXT = 5L * 1024 * 1024

internal fun readText(file: File): String {
    if (file.length() > MAX_TEXT) throw ExtensionProblem(Flaw.TooLarge)
    return file.readText()
}

private fun checkedName(name: String): String {
    val isUnsafe = name.isEmpty() || name.startsWith('/') || '\\' in name || '\u0000' in name ||
        name.removeSuffix("/").split('/').any { it.isEmpty() || it == "." || it == ".." }
    if (isUnsafe) throw ExtensionProblem(Flaw.Unsafe, name)
    return name
}

private fun isWanted(name: String) =
    "/node_modules/" !in name && name.substringAfterLast('/').substringAfterLast('.', "").lowercase() !in CODE

private fun copy(source: InputStream, file: File, most: Long): Long {
    var size = 0L
    file.outputStream().use { target ->
        val part = ByteArray(64 * 1024)
        while (true) {
            val count = source.read(part)
            if (count < 0) break
            size += count
            if (size > most) throw ExtensionProblem(Flaw.TooLarge)
            target.write(part, 0, count)
        }
    }
    return size
}
