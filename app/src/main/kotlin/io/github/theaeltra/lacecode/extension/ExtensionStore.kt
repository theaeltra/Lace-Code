package io.github.theaeltra.lacecode.extension

import io.github.theaeltra.lacecode.theme.ThemeProblem
import io.github.theaeltra.lacecode.theme.readTheme
import java.io.File
import java.io.IOException
import java.util.UUID

/** An extension in the app's own storage. */
internal class Installed(val manifest: Manifest, val folder: File) {
    val id get() = manifest.id

    /** The content of a file of this extension. */
    fun text(path: String): String {
        val file = File(folder, path)
        if (!file.canonicalPath.startsWith(folder.canonicalPath + File.separator)) {
            throw ExtensionProblem(Flaw.Unsafe, path)
        }
        return readText(file)
    }
}

/** Keeps the installed extensions, each in a folder of its own. Blocking, one call at a time. */
internal class ExtensionStore(private val folder: File) {
    /** The installed extensions by name. Clears away what an interrupted installation left. */
    fun read(): List<Installed> {
        val folders = folder.listFiles { file -> file.isDirectory }.orEmpty()
        folders.filter { it.name.startsWith('.') }.forEach { it.deleteRecursively() }
        val found = folders.filterNot { it.name.startsWith('.') }.mapNotNull { file ->
            try {
                Installed(manifestIn(file), file)
            } catch (_: ExtensionProblem) {
                null
            } catch (_: IOException) {
                null
            }
        }
        return found.groupBy { it.id }.values
            .map { copies ->
                val newest = copies.maxBy { it.folder.lastModified() }
                copies.filter { it !== newest }.forEach { it.folder.deleteRecursively() }
                newest
            }
            .sortedBy { it.manifest.title.lowercase() }
    }

    /** Installs a `.vsix`, and replaces other versions of it. After a failure everything is as before. */
    fun install(archive: File, expected: String? = null): Installed {
        val fresh = File(folder, ".new-${UUID.randomUUID()}")
        if (!fresh.mkdirs()) throw IOException("cannot create ${fresh.name}")
        try {
            val manifest = unpack(archive, fresh)
            if (expected != null && manifest.id != expected.lowercase()) throw ExtensionProblem(Flaw.Broken)
            if (!hasReadableTheme(Installed(manifest, fresh))) throw ExtensionProblem(Flaw.NothingUsable)
            fresh.setLastModified(System.currentTimeMillis())
            val target = File(folder, "${manifest.id}-${manifest.version}")
            val old = File(folder, ".old-${UUID.randomUUID()}")
            val hasOld = target.exists()
            if (hasOld && !target.renameTo(old)) throw IOException("cannot replace ${target.name}")
            if (!fresh.renameTo(target)) {
                if (hasOld) old.renameTo(target)
                throw IOException("cannot create ${target.name}")
            }
            old.deleteRecursively()
            copiesOf(manifest.id).filter { it != target }.forEach { it.deleteRecursively() }
            return Installed(manifest, target)
        } finally {
            fresh.deleteRecursively()
        }
    }

    fun remove(id: String) = copiesOf(id).forEach { copy ->
        // Hidden first, so that it is gone even when deleting is interrupted.
        val hidden = File(folder, ".old-${UUID.randomUUID()}")
        if (!copy.renameTo(hidden)) throw IOException("cannot delete ${copy.name}")
        hidden.deleteRecursively()
    }

    private fun copiesOf(id: String) = folder.listFiles { file -> file.isDirectory && !file.name.startsWith('.') }
        .orEmpty()
        .filter { file -> runCatching { manifestIn(file).id == id }.getOrDefault(false) }

    private fun hasReadableTheme(extension: Installed) = extension.manifest.themes.any { theme ->
        try {
            readTheme(theme.path, extension::text)
            true
        } catch (_: ThemeProblem) {
            false
        } catch (_: ExtensionProblem) {
            false
        } catch (_: IOException) {
            false
        }
    }
}
