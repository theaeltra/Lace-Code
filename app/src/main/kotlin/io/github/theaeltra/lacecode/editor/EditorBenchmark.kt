package io.github.theaeltra.lacecode.editor

import android.view.Window
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.delay

internal class EditorMeasurement(
    val refreshRate: Float,
    val scrolling: FrameStats,
    val typing: FrameStats,
    /** From an edit to its frame. Null before Android 10. */
    val latency: FrameStats?,
)

/** Scrolls and types by itself, and measures the frames. The text ends up as it was. */
internal suspend fun measureEditor(view: EditorView, window: Window): EditorMeasurement {
    val document = checkNotNull(view.document)
    val latencies = ArrayList<Long>()
    view.stopScrolling()
    view.setHandles(false)
    FrameMeter(window).use { meter ->
        try {
            delay(SETTLE_MS)
            meter.take()
            scroll(view)
            delay(SETTLE_MS)
            val scrolling = meter.take()

            val middle = document.positionAt(document.rowCount / 2, 0f)
            view.edit(follow = true) { document.select(middle, middle) }
            delay(SETTLE_MS)
            meter.take()
            view.onEditDrawn = { latencies += it }
            type(view, document)
            delay(SETTLE_MS)
            val typing = meter.take()
            return EditorMeasurement(
                refreshRate = view.display?.refreshRate ?: 0f,
                scrolling = scrolling,
                typing = typing,
                latency = FrameStats.of(latencies).takeIf { it.count > 0 },
            )
        } finally {
            view.onEditDrawn = null
        }
    }
}

private suspend fun scroll(view: EditorView) {
    val speed = view.resources.displayMetrics.density * SCROLL_DP_PER_SECOND
    val start = withFrameNanos { it }
    var last = start
    var direction = 1
    while (last - start < SCROLL_NANOS) {
        withFrameNanos { now ->
            val distance = (speed * (now - last) / 1_000_000_000).toInt()
            last = now
            if (distance > 0 && !view.moveBy(0, direction * distance)) direction = -direction
        }
    }
}

private suspend fun type(view: EditorView, document: EditorDocument) {
    val start = document.head
    try {
        repeat(TYPED / SNIPPET.length) {
            for (letter in SNIPPET) {
                // The way a keyboard types, only faster.
                view.edit(follow = true) { document.commit(letter.toString(), 1) }
                delay(KEY_MS)
            }
        }
    } finally {
        view.edit(follow = true) {
            document.select(start, document.head)
            document.delete(Motion.Left)
        }
    }
}

private const val SETTLE_MS = 400L
private const val SCROLL_NANOS = 6_000_000_000L
private const val SCROLL_DP_PER_SECOND = 2_500f
private const val KEY_MS = 60L
private const val TYPED = 200
private const val SNIPPET = "let total = values.len() * 2; // ok "
