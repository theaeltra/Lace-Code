package io.github.theaeltra.lacecode.workbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.host.HostPath
import kotlin.math.abs

/** Both numbers start at 1. */
internal data class Place(val path: HostPath, val line: Int, val column: Int)

/** Where the cursor has been, for going back and forward. Only for the main thread. */
internal class Places {
    private val places = mutableListOf<Place>()
    private var index = -1

    /** The next visit is the arrival after going back or forward. */
    private var isArriving = false

    var canGoBack by mutableStateOf(false)
        private set
    var canGoForward by mutableStateOf(false)
        private set

    /** Called wherever the cursor goes. Only another file or a jump makes a new place. */
    fun visit(place: Place) {
        val hasArrived = isArriving
        isArriving = false
        val current = places.getOrNull(index)
        if (current == place) return
        if (current != null && current.path == place.path && (hasArrived || abs(current.line - place.line) <= NEAR)) {
            places[index] = place
            return
        }
        while (places.lastIndex > index) places.removeAt(places.lastIndex)
        places += place
        if (places.size > MOST) places.removeAt(0)
        index = places.lastIndex
        show()
    }

    fun back() = go(-1)

    fun forward() = go(1)

    private fun go(step: Int): Place? {
        val place = places.getOrNull(index + step) ?: return null
        index += step
        isArriving = true
        show()
        return place
    }

    fun onMoved(from: HostPath, to: HostPath) {
        for (i in places.indices) places[i] = places[i].copy(path = places[i].path.moved(from, to))
    }

    fun onDeleted(path: HostPath) {
        val before = places.take(index + 1).count { !it.path.isIn(path) }
        places.removeAll { it.path.isIn(path) }
        index = if (places.isEmpty()) -1 else maxOf(0, before - 1)
        show()
    }

    private fun show() {
        canGoBack = index > 0
        canGoForward = index < places.lastIndex
    }

    private companion object {
        /** In lines. The same as in VS Code. */
        const val NEAR = 10
        const val MOST = 50
    }
}
