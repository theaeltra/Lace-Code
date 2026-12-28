package io.github.theaeltra.lacecode.workbench

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import io.github.theaeltra.lacecode.host.HostPath
import kotlinx.coroutines.delay

private const val HOVER_MS = 600L

/** Items of the explorer on their way to another folder, held by a finger. */
internal class TreeDrag(private val explorer: Explorer, private val list: LazyListState) {
    var paths by mutableStateOf<List<HostPath>>(emptyList())
        private set

    /** Of the finger, within the list. */
    var position by mutableStateOf(Offset.Zero)
        private set

    val isActive get() = paths.isNotEmpty()

    private val row by derivedStateOf { rowAt(position) }

    /** Where the items go when the finger lifts now. Null when they cannot go there. */
    val target: HostPath? by derivedStateOf {
        val size = list.layoutInfo.viewportSize
        val isInside = position.x in 0f..size.width.toFloat() && position.y in 0f..size.height.toFloat()
        if (!isActive || !isInside) null else folderOf(row, explorer.root).takeIf { canDrop(paths, it) }
    }

    /** The closed folder under the finger. */
    val closedFolder: HostPath? by derivedStateOf {
        (row as? TreeRow.Item)?.takeIf { it.isFolder && !it.isExpanded && it.path == target }?.path
    }

    fun rowAt(position: Offset): TreeRow? {
        val y = position.y.toInt()
        val item = list.layoutInfo.visibleItemsInfo.firstOrNull { y >= it.offset && y < it.offset + it.size }
        return item?.let { explorer.rows.getOrNull(it.index) }?.takeIf { it.key == item.key }
    }

    fun start(path: HostPath) {
        val marked = explorer.marked.orEmpty()
        paths = if (path in marked) explorer.targets() else listOf(path)
    }

    fun move(position: Offset) {
        this.position = position
    }

    fun drop() {
        target?.let { explorer.transfer(paths, it, isCopy = false) }
    }

    fun stop() {
        paths = emptyList()
    }

    /** From -1 to 1, faster the closer the finger is to the top or the bottom. */
    fun scrollSpeed(edge: Float): Float {
        val fromBottom = list.layoutInfo.viewportSize.height - position.y
        return when {
            position.y < edge -> (position.y / edge - 1).coerceAtLeast(-1f)
            fromBottom < edge -> (1 - fromBottom / edge).coerceAtMost(1f)
            else -> 0f
        }
    }
}

/** Scrolls at the edges and opens the folder the finger rests on. */
@Composable
internal fun DragEffects(drag: TreeDrag, explorer: Explorer, list: LazyListState) {
    val density = LocalDensity.current
    LaunchedEffect(drag, drag.isActive) {
        val edge = with(density) { 48.dp.toPx() }
        val step = with(density) { 10.dp.toPx() }
        while (drag.isActive) {
            withFrameNanos { }
            val speed = drag.scrollSpeed(edge)
            if (speed != 0f) list.scrollBy(speed * step)
        }
    }
    val folder = drag.closedFolder
    LaunchedEffect(drag, folder) {
        if (folder != null) {
            delay(HOVER_MS)
            explorer.expand(folder)
        }
    }
}

/**
 * Holding a row and lifting calls [onHold], and so does a right click. Holding and moving drags it. It sits on the list instead of the rows,
 * because a row that scrolls out of sight would end its own gesture.
 */
internal fun Modifier.treeGestures(drag: TreeDrag, onLongPress: () -> Unit, onHold: (HostPath) -> Unit) =
    pointerInput(drag) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (currentEvent.buttons.isSecondaryPressed) return@awaitEachGesture
            val item = drag.rowAt(down.position) as? TreeRow.Item ?: return@awaitEachGesture
            if (!isHeld(down)) return@awaitEachGesture
            onLongPress()
            try {
                val isLifted = followFinger(down, drag, item.path)
                when {
                    !isLifted -> Unit
                    drag.isActive -> drag.drop()
                    else -> onHold(item.path)
                }
            } finally {
                drag.stop()
            }
        }
    }.pointerInput(drag) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type != PointerEventType.Press || !event.buttons.isSecondaryPressed) continue
                val item = drag.rowAt(event.changes.first().position) as? TreeRow.Item ?: continue
                event.changes.forEach { it.consume() }
                onHold(item.path)
            }
        }
    }

private suspend fun AwaitPointerEventScope.isHeld(down: PointerInputChange): Boolean {
    val isOver = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
        var isWaiting = true
        while (isWaiting) {
            val event = awaitPointerEvent(PointerEventPass.Final)
            val change = event.changes.firstOrNull { it.id == down.id }
            isWaiting = change != null && event.changes.size == 1 && !change.changedToUpIgnoreConsumed() &&
                (change.position - down.position).getDistance() <= viewConfiguration.touchSlop
        }
        true
    }
    return isOver == null
}

/** True when the finger was lifted, false when the system took the gesture away. */
private suspend fun AwaitPointerEventScope.followFinger(
    down: PointerInputChange,
    drag: TreeDrag,
    path: HostPath,
): Boolean {
    while (true) {
        // Before the list and the row, which would scroll and click.
        val event = awaitPointerEvent(PointerEventPass.Initial)
        val change = event.changes.firstOrNull { it.id == down.id } ?: return false
        val wasConsumed = change.isConsumed
        event.changes.forEach { it.consume() }
        if (change.changedToUpIgnoreConsumed()) return !wasConsumed
        val distance = (change.position - down.position).getDistance()
        if (!drag.isActive && distance > viewConfiguration.touchSlop) {
            drag.move(change.position)
            drag.start(path)
        }
        if (drag.isActive) drag.move(change.position)
    }
}
