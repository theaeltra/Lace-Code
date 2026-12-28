package io.github.theaeltra.lacecode.editor

import android.os.Build
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import android.widget.Magnifier
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Gestures of the editor, see "Editor touch behavior" in `docs/DESIGN.md`. */
internal class EditorTouch(private val view: EditorView) :
    GestureDetector.SimpleOnGestureListener(), ScaleGestureDetector.OnScaleGestureListener {

    private enum class Drag { None, Words, Lines, Handle, Scrollbar }

    private val density = view.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(view.context).scaledTouchSlop
    private val gestures = GestureDetector(view.context, this)
    private val scaling = ScaleGestureDetector(view.context, this).apply {
        // It would take the drag that follows a double tap.
        isQuickScaleEnabled = false
    }
    private val magnifier =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Magnifier.Builder(view).build() else null
    private var magnified = false

    private var drag = Drag.None

    /** What the drag started with: a word, a line, or the other end of the selection. */
    private var originStart = 0
    private var originEnd = 0
    private var handle = HandleSide.Caret

    /** From the finger to the place that it drags. */
    private var grabX = 0f
    private var grabY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var moved = false

    /** The two fingers of a zoom must not scroll or tap afterwards. */
    private var zoomed = false
    private var sideways = true
    private var stoppedFling = false
    private var doubleTapAt = 0L

    private val autoscroll = object : Runnable {
        override fun run() {
            val edge = 32 * density
            val y = when {
                lastY < edge -> lastY - edge
                lastY > view.height - edge -> lastY - (view.height - edge)
                else -> 0f
            }
            val x = when {
                lastX < edge -> lastX - edge
                lastX > view.width - edge -> lastX - (view.width - edge)
                else -> 0f
            }
            if (view.moveBy((x / 4).toInt(), (y / 4).toInt())) dragTo(lastX, lastY)
            view.postOnAnimation(this)
        }
    }

    fun onTouch(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            zoomed = false
            moved = false
            downX = event.x
            downY = event.y
            lastX = event.x
            lastY = event.y
            stoppedFling = view.stopScrolling()
            view.parent?.requestDisallowInterceptTouchEvent(true)
            grab(event.x, event.y)
        }
        // A drag that began with this touch keeps it from the detectors.
        val grabbed = drag == Drag.Handle || drag == Drag.Scrollbar
        if (!grabbed) {
            if (drag == Drag.None) scaling.onTouchEvent(event)
            gestures.onTouchEvent(event)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> if (drag != Drag.None) onDragMove(event.x, event.y)
            MotionEvent.ACTION_UP -> if (drag != Drag.None) endDrag(finished = true)
            MotionEvent.ACTION_CANCEL -> cancel()
        }
        return true
    }

    fun cancel() {
        if (drag != Drag.None) endDrag(finished = false)
    }

    /** The magnifier copies what is on the screen, so it follows each frame. */
    fun onDrawn() {
        if (magnified) view.postOnAnimation { if (magnified) magnifier?.update() }
    }

    // Drags

    private fun grab(x: Float, y: Float) {
        val document = view.document ?: return
        val touched = view.handleAt(x, y)
        if (touched != null) {
            handle = touched
            val position = if (touched == HandleSide.Start) document.selectionStart else document.selectionEnd
            originStart = if (touched == HandleSide.Start) document.selectionEnd else document.selectionStart
            val row = document.rowOf(position)
            grabX = view.xOf(document.locatedColumn) - x
            grabY = view.topOf(row) + view.rowHeight / 2f - y
            drag = Drag.Handle
        } else if (view.hasScrollbar && x > view.width - 24 * density) {
            val top = view.scrollFraction * (view.height - view.thumbHeight)
            if (y in top..top + view.thumbHeight) {
                grabY = top - y
                drag = Drag.Scrollbar
            }
        }
    }

    private fun startSelection(kind: Drag, x: Float, y: Float) {
        val document = view.document ?: return
        val position = view.positionAt(x, y)
        view.requestFocus()
        view.edit(follow = false) {
            if (kind == Drag.Lines) document.selectLine(position) else document.selectWord(position)
        }
        originStart = document.selectionStart
        originEnd = document.selectionEnd
        view.setHandles(true)
        view.hideMenu()
        drag = kind
    }

    private fun onDragMove(x: Float, y: Float) {
        lastX = x
        lastY = y
        if (!moved) {
            if (abs(x - downX) < slop && abs(y - downY) < slop) return
            moved = true
            if (drag != Drag.Scrollbar) {
                view.hideMenu()
                view.postOnAnimation(autoscroll)
            }
        }
        dragTo(x, y)
    }

    private fun dragTo(x: Float, y: Float) {
        val document = view.document ?: return
        when (drag) {
            Drag.None -> Unit
            Drag.Scrollbar -> {
                val room = view.height - view.thumbHeight
                if (room > 0) view.scrollToFraction((y + grabY) / room)
            }
            Drag.Handle -> {
                val position = view.positionAt(x + grabX, y + grabY)
                if (handle == HandleSide.Caret) {
                    if (position != document.head) view.edit(follow = false) { document.select(position, position) }
                } else if (position != originStart && position != document.head) {
                    // An empty selection would turn into a cursor under the finger.
                    view.edit(follow = false) { document.select(originStart, position) }
                }
                magnify(x + grabX, document)
            }
            Drag.Words, Drag.Lines -> {
                val position = view.positionAt(x, y)
                view.edit(follow = false) {
                    if (drag == Drag.Lines) document.selectLine(position) else document.selectWord(position)
                    val start = document.selectionStart
                    val end = document.selectionEnd
                    if (start < originStart) {
                        document.select(originEnd, start)
                    } else {
                        document.select(originStart, max(originEnd, end))
                    }
                }
            }
        }
    }

    private fun magnify(x: Float, document: EditorDocument) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val y = view.topOf(document.caretRow) + view.rowHeight / 2f
        magnifier?.show(min(max(0f, x), view.width.toFloat()), y)
        magnified = true
    }

    private fun endDrag(finished: Boolean) {
        val ended = drag
        drag = Drag.None
        view.removeCallbacks(autoscroll)
        if (magnified) {
            magnified = false
            magnifier?.dismiss()
        }
        if (!finished || ended == Drag.Scrollbar) return
        when {
            ended == Drag.Handle && !moved -> view.toggleMenu()
            ended == Drag.Handle && handle == HandleSide.Caret -> Unit
            else -> view.showMenu()
        }
    }

    // Taps

    override fun onDown(event: MotionEvent) = true

    override fun onSingleTapUp(event: MotionEvent): Boolean {
        val document = view.document ?: return false
        // A tap that stops the scrolling is only that.
        if (zoomed || drag != Drag.None || stoppedFling) return false
        val position = view.positionAt(event.x, event.y)
        val near = abs(event.x - tapX) < 48 * density && abs(event.y - tapY) < 48 * density
        val isTriple = near && event.eventTime - doubleTapAt < TRIPLE_TAP_MS
        doubleTapAt = 0
        if (isTriple || view.isInGutter(event.x)) {
            view.requestFocus()
            view.edit(follow = false) { document.selectLine(position) }
            view.setHandles(true)
            view.showMenu()
            return true
        }
        view.edit(follow = false) { document.select(position, position) }
        view.hideMenu()
        view.setHandles(true)
        view.showKeyboard()
        return true
    }

    private var tapX = 0f
    private var tapY = 0f

    /** Comes with the second touch, which may go on to drag. */
    override fun onDoubleTap(event: MotionEvent): Boolean {
        if (zoomed || drag != Drag.None) return false
        doubleTapAt = event.eventTime
        tapX = event.x
        tapY = event.y
        startSelection(if (view.isInGutter(event.x)) Drag.Lines else Drag.Words, event.x, event.y)
        return true
    }

    override fun onLongPress(event: MotionEvent) {
        if (zoomed || drag != Drag.None || scaling.isInProgress) return
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        startSelection(if (view.isInGutter(event.x)) Drag.Lines else Drag.Words, event.x, event.y)
    }

    // Scrolling and zoom

    override fun onScroll(first: MotionEvent?, event: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
        if (zoomed || drag != Drag.None) return false
        if (!moved) {
            moved = true
            // A mostly vertical movement stays vertical.
            sideways = abs(event.x - downX) * 2 > abs(event.y - downY)
        }
        view.moveBy(if (sideways) distanceX.toInt() else 0, distanceY.toInt())
        return true
    }

    override fun onFling(first: MotionEvent?, event: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
        if (zoomed || drag != Drag.None) return false
        view.fling(if (sideways) -velocityX.toInt() else 0, -velocityY.toInt())
        return true
    }

    override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
        zoomed = true
        view.hideMenu()
        return true
    }

    override fun onScale(detector: ScaleGestureDetector): Boolean {
        view.zoom(detector.scaleFactor, detector.focusX, detector.focusY)
        return true
    }

    override fun onScaleEnd(detector: ScaleGestureDetector) = view.endZoom(detector.focusY)

    private companion object {
        const val TRIPLE_TAP_MS = 500L
    }
}
