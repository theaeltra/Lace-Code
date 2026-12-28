package io.github.theaeltra.lacecode.terminal

import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import kotlin.math.abs

/** Taps, drags, and zooming in a [TerminalView]. */
internal class TerminalTouch(private val view: TerminalView) :
    GestureDetector.SimpleOnGestureListener(),
    ScaleGestureDetector.OnScaleGestureListener {

    /** [Program]: the program follows a mouse with a pressed button. */
    private enum class Drag { None, Handle, Selection, Program }

    private val density = view.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(view.context).scaledTouchSlop
    private val gestures = GestureDetector(view.context, this)
    private val scaling = ScaleGestureDetector(view.context, this).apply { isQuickScaleEnabled = false }

    private var drag = Drag.None

    /** From the finger to the place that it drags. */
    private var grabX = 0f
    private var grabY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private var zoomed = false
    private var stoppedFling = false
    private var isMouse = false
    private var clicks = 0
    private var clickedAt = 0L
    private var clickX = 0f
    private var clickY = 0f

    private val autoscroll = object : Runnable {
        override fun run() {
            val edge = 32 * density
            val y = when {
                lastY < edge -> edge - lastY
                lastY > view.height - edge -> view.height - edge - lastY
                else -> 0f
            }
            if (y != 0f && view.scrollHistory((y / 4).toInt())) dragTo(lastX, lastY)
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
            isMouse = event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE
            view.grabAt(event.x, event.y)?.let { (x, y) ->
                grabX = x
                grabY = y
                drag = Drag.Handle
            }
            if (isMouse && drag == Drag.None) click(event)
        }
        if (drag != Drag.Handle && !isMouse) {
            if (drag == Drag.None) scaling.onTouchEvent(event)
            gestures.onTouchEvent(event)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> if (drag != Drag.None) onDragMove(event.x, event.y)
            MotionEvent.ACTION_UP -> when {
                drag != Drag.None -> endDrag(finished = true)
                !zoomed -> view.endScroll()
            }
            MotionEvent.ACTION_CANCEL -> cancel()
        }
        return true
    }

    private fun click(event: MotionEvent) {
        val shift = event.metaState and KeyEvent.META_SHIFT_ON != 0
        // Shift keeps the mouse away from the program, as in other terminals.
        val isForProgram = view.screen?.takesMouse == true && !shift
        if (event.isButtonPressed(MotionEvent.BUTTON_SECONDARY)) {
            view.requestFocus()
            if (isForProgram) {
                view.press(TerminalScreen.RIGHT, event.x, event.y)
                view.release(TerminalScreen.RIGHT, event.x, event.y)
            } else {
                view.touchLinkAt(event.x, event.y)
                view.showMenu()
            }
            return
        }
        if (!event.isButtonPressed(MotionEvent.BUTTON_PRIMARY)) return
        view.hideMenu()
        view.requestFocus()
        if (isForProgram) {
            view.press(TerminalScreen.LEFT, event.x, event.y)
            drag = Drag.Program
            return
        }
        val isNear = abs(event.x - clickX) < slop && abs(event.y - clickY) < slop
        val isAgain = isNear && event.eventTime - clickedAt < ViewConfiguration.getDoubleTapTimeout()
        clicks = if (isAgain) clicks % 3 + 1 else 1
        clickedAt = event.eventTime
        clickX = event.x
        clickY = event.y
        val unit = when (clicks) {
            1 -> TerminalScreen.LETTER
            2 -> TerminalScreen.WORD
            else -> TerminalScreen.LINE
        }
        view.select(event.x, event.y, unit)
        drag = Drag.Selection
    }

    fun cancel() {
        if (drag != Drag.None) endDrag(finished = false)
    }

    private fun onDragMove(x: Float, y: Float) {
        lastX = x
        lastY = y
        if (drag == Drag.Program) {
            view.drag(x, y)
            return
        }
        if (!moved) {
            if (abs(x - downX) < slop && abs(y - downY) < slop) return
            moved = true
            view.hideMenu()
            view.postOnAnimation(autoscroll)
        }
        dragTo(x, y)
    }

    private fun dragTo(x: Float, y: Float) {
        if (drag == Drag.Handle) view.selectTo(x + grabX, y + grabY) else view.selectTo(x, y)
    }

    private fun endDrag(finished: Boolean) {
        val ended = drag
        drag = Drag.None
        view.removeCallbacks(autoscroll)
        if (ended == Drag.Program) {
            view.release(TerminalScreen.LEFT, lastX, lastY)
            return
        }
        if (isMouse) {
            if (finished && !moved && clicks == 1) {
                view.clearSelection()
                view.openLinkAt(lastX, lastY)
            }
            return
        }
        if (finished) view.showMenu()
    }

    override fun onDown(event: MotionEvent) = true

    override fun onSingleTapUp(event: MotionEvent): Boolean {
        val screen = view.screen ?: return false
        if (zoomed || drag != Drag.None || stoppedFling) return false
        view.hideMenu()
        if (screen.hasSelection) {
            view.clearSelection()
            return true
        }
        view.requestFocus()
        if (screen.takesMouse) {
            view.press(TerminalScreen.LEFT, event.x, event.y)
            view.release(TerminalScreen.LEFT, event.x, event.y)
            // A program without a cursor has nothing to type into. The panel has a button for the keyboard.
            if (screen.cursorShape != CursorShape.Hidden) view.showKeyboard()
        } else if (!view.openLinkAt(event.x, event.y)) {
            view.showKeyboard()
        }
        return true
    }

    override fun onLongPress(event: MotionEvent) {
        if (zoomed || drag != Drag.None || view.screen == null) return
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        view.requestFocus()
        view.touchLinkAt(event.x, event.y)
        view.select(event.x, event.y, TerminalScreen.WORD)
        drag = Drag.Selection
    }

    override fun onScroll(first: MotionEvent?, event: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
        if (zoomed || drag != Drag.None) return false
        view.scrollAt(-distanceY, event.x, event.y)
        return true
    }

    override fun onFling(first: MotionEvent?, event: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
        if (zoomed || drag != Drag.None) return false
        view.fling(velocityY.toInt(), event.x, event.y)
        return true
    }

    override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
        zoomed = true
        view.hideMenu()
        return true
    }

    override fun onScale(detector: ScaleGestureDetector): Boolean {
        view.zoom(detector.scaleFactor)
        return true
    }

    override fun onScaleEnd(detector: ScaleGestureDetector) = view.endZoom()
}
