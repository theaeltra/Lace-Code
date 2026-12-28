package io.github.theaeltra.lacecode.workbench

import io.github.theaeltra.lacecode.host.HostException
import io.github.theaeltra.lacecode.host.HostFiles
import io.github.theaeltra.lacecode.host.HostPath
import io.github.theaeltra.lacecode.host.OnConflict

/** Android's shared storage, where files cannot be executed or linked. */
internal fun isOnSharedStorage(path: HostPath, home: HostPath) =
    listOf(home.child("storage"), HostPath("/storage"), HostPath("/sdcard")).any { path.isIn(it) }

/** Copies [item] into [folder], which is created if needed, next to anything with the same name. */
internal suspend fun HostFiles.copyInto(folder: HostPath, item: HostPath): HostPath {
    try {
        createFolder(folder)
    } catch (error: HostException) {
        if (error.code != "exists") throw error
    }
    return copy(item, folder.child(item.name), OnConflict.KeepBoth).path
}
