package io.github.theaeltra.lacecode.terminal

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.os.SystemClock
import android.text.InputType
import android.util.TypedValue
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.OverScroller
import android.widget.Toast
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.editor.KeyTarget
import io.github.theaeltra.lacecode.theme.WorkbenchColors
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Shows one [TerminalSession] and sends it what the user types. */
@SuppressLint("ViewConstructor")
internal class TerminalView(context: Context, colors: WorkbenchColors) : View(context), KeyTarget {
    private val painter = TerminalPainter(context, colors)
    private val palette = terminalPalette(colors)
    private val inputMethods = context.getSystemService(InputMethodManager::class.java)
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private val density = resources.displayMetrics.density
    private val margin = 4 * density
    private val scroller = OverScroller(context)
    private val menu = TerminalMenu(this)
    private val touch = TerminalTouch(this)
    private val blink = Runnable {
        isCursorOn = !isCursorOn
        invalidate()
    }
    private val hideScrollbar = Runnable { invalidate() }

    var session: TerminalSession? = null
        private set
    var screen: TerminalScreen? = null
        private set

    /** In sp. Kept by the owner, because the view does not live long. */
    var fontSize = DEFAULT_SIZE
        set(value) {
            field = value.coerceIn(MIN_SIZE, MAX_SIZE)
            painter.textSize = sp(field)
            fit()
            invalidate()
        }
    var onZoomed: ((Float) -> Unit)? = null

    /** Turns typed text into a key press while a modifier is held. True when it used the text up. */
    var interceptText: ((String) -> Boolean)? = null

    /** Opens a link. The function is for a link that leads nowhere: the tap was only a tap then. */
    var onLink: ((TerminalLink, () -> Unit) -> Unit)? = null

    /** The selection should go to the agent. */
    var onAskAgent: (() -> Unit)? = null

    /** The link under the last long press, for the menu. */
    var touchedLink: TerminalLink? = null
        private set

    private var isCursorOn = true
    private var isZooming = false
    private var isMouseSelection = false
    private var accent = 0

    /** How far the view is scrolled up beyond whole lines. */
    private var pixels = 0
    private var scrollbarUntil = 0L
    private var flungTo = 0
    private var pointerX = 0f
    private var pointerY = 0f

    private val redraw = { postInvalidateOnAnimation() }

    /** What a swipe has not yet passed on to a program that scrolls itself. */
    private var wheel = 0f

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        defaultFocusHighlightEnabled = false
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
        painter.textSize = sp(fontSize)
    }

    private fun sp(size: Float) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size, resources.displayMetrics)

    fun show(session: TerminalSession?) {
        if (session === this.session) return
        // Another view may have taken over already.
        this.session?.let { if (it.onOutput === redraw) it.onOutput = null }
        stopScrolling()
        hideMenu()
        pixels = 0
        this.session = session
        screen = session?.grid as? TerminalScreen
        screen?.setPalette(palette)
        session?.onOutput = redraw
        fit()
        inputMethods.restartInput(this)
        invalidate()
    }

    /** Gives the program as many cells as there is room for. */
    private fun fit() {
        val session = session ?: return
        if (width == 0 || height == 0 || isZooming) return
        val columns = ((width - 2 * margin) / painter.cell).toInt()
        val rows = height / painter.rowHeight
        session.resize(
            max(rows, TerminalScreen.MIN_ROWS),
            max(columns, TerminalScreen.MIN_COLUMNS),
            painter.cell.roundToInt(),
            painter.rowHeight,
        )
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        fit()
    }

    // Places

    /** Where row 0 starts. The rows are above the view while there are more than fit, and the cursor is low. */
    private fun top(screen: TerminalScreen): Int {
        val rows = screen.rows * painter.rowHeight
        val isCursorVisible = (screen.cursorRow + 1) * painter.rowHeight <= height
        return pixels + if (rows <= height || isCursorVisible) 0 else height - rows
    }

    private fun rowAt(y: Float): Int {
        val screen = screen ?: return 0
        return floor((y - top(screen)) / painter.rowHeight).toInt().coerceIn(-1, screen.rows - 1)
    }

    private fun columnAt(x: Float) = (x - margin) / painter.cell

    private fun cellAt(x: Float) = columnAt(x).toInt().coerceIn(0, max(0, (screen?.columns ?: 1) - 1))

    // Drawing

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val screen = screen ?: return
        screen.refresh()
        if (screen.scrolled >= screen.history) pixels = 0
        val isActive = isFocused && hasWindowFocus()
        val top = top(screen)
        val isAbove = pixels > 0
        screen.fetch(above = isAbove, showsBlock = isActive && isCursorOn)
        canvas.drawColor(screen.background)
        painter.drawRows(canvas, screen, margin, (top - if (isAbove) painter.rowHeight else 0).toFloat())
        val hasCursor = screen.cursorShape != CursorShape.Hidden && session?.end == null
        if (hasCursor && (!isActive || isCursorOn)) painter.drawCursor(canvas, screen, margin, top.toFloat(), isActive)
        if (screen.hasSelection && !isMouseSelection) {
            drawHandle(canvas, screen, isStart = true)
            drawHandle(canvas, screen, isStart = false)
        }
        drawScrollbar(canvas, screen)
        removeCallbacks(blink)
        if (isActive && hasCursor && screen.cursorBlinks) postDelayed(blink, BLINK_MS) else isCursorOn = true
    }

    private fun drawHandle(canvas: Canvas, screen: TerminalScreen, isStart: Boolean) =
        painter.drawHandle(canvas, handleX(screen, isStart), handleY(screen, isStart), isStart)

    private fun drawScrollbar(canvas: Canvas, screen: TerminalScreen) {
        if (screen.history == 0 || SystemClock.uptimeMillis() >= scrollbarUntil) return
        val all = (screen.history + screen.rows).toFloat()
        val length = max(32 * density, height * screen.rows / all)
        val passed = (screen.history - screen.scrolled) / screen.history.toFloat()
        val y = passed * (height - length)
        painter.drawScrollbar(canvas, width - 6 * density, y, width - 2 * density, y + length)
    }

    // Scrolling

    /** Scrolls where a finger or a mouse wheel is. A program that scrolls itself gets whole rows. */
    fun scrollAt(distance: Float, x: Float, y: Float) {
        val screen = screen ?: return
        pointerX = x
        pointerY = y
        screen.refresh()
        if (!screen.takesWheel) {
            wheel += distance
            val whole = wheel.toInt()
            wheel -= whole
            scrollHistory(whole)
            return
        }
        wheel += distance
        val rows = (wheel / painter.rowHeight).toInt()
        if (rows == 0) return
        wheel -= rows * painter.rowHeight
        session?.send(screen.wheel(rows, rowAt(y), cellAt(x)))
    }

    /** Up when positive. False at the end of the way. */
    fun scrollHistory(distance: Int): Boolean {
        val screen = screen ?: return false
        screen.refresh()
        val height = painter.rowHeight
        val old = screen.scrolled * height + pixels
        val new = (old + distance).coerceIn(0, screen.history * height)
        if (new == old) return false
        val lines = new / height - screen.scrolled
        if (lines != 0) screen.scroll(lines)
        pixels = new % height
        scrollbarUntil = SystemClock.uptimeMillis() + SCROLLBAR_MS
        removeCallbacks(hideScrollbar)
        postDelayed(hideScrollbar, SCROLLBAR_MS + 50)
        menu.hideWhileScrolling()
        invalidate()
        return true
    }

    fun fling(velocity: Int, x: Float, y: Float) {
        pointerX = x
        pointerY = y
        flungTo = 0
        scroller.fling(0, 0, 0, velocity, 0, 0, Int.MIN_VALUE, Int.MAX_VALUE)
        postInvalidateOnAnimation()
    }

    override fun computeScroll() {
        if (!scroller.computeScrollOffset()) return
        val distance = scroller.currY - flungTo
        flungTo = scroller.currY
        if (screen?.takesWheel == true) {
            scrollAt(distance.toFloat(), pointerX, pointerY)
        } else if (distance != 0 && !scrollHistory(distance)) {
            scroller.forceFinished(true)
        }
        if (scroller.isFinished) endScroll() else postInvalidateOnAnimation()
    }

    /** True when it was moving. */
    fun stopScrolling(): Boolean {
        val isMoving = !scroller.isFinished
        scroller.forceFinished(true)
        wheel = 0f
        return isMoving
    }

    /** Leaves no half line at the bottom, where new output appears. */
    fun endScroll() {
        if (!scroller.isFinished || pixels == 0 || screen?.scrolled != 0) return
        pixels = 0
        invalidate()
    }

    private fun scrollToEnd() {
        stopScrolling()
        pixels = 0
        screen?.scrollToEnd()
    }

    fun zoom(factor: Float) {
        isZooming = true
        fontSize *= factor
    }

    fun endZoom() {
        isZooming = false
        fontSize = (fontSize * 2).roundToInt() / 2f
        fit()
        onZoomed?.invoke(fontSize)
    }

    // Selection

    private fun handleX(screen: TerminalScreen, isStart: Boolean) =
        margin + painter.cell * if (isStart) screen.selectionStartColumn else screen.selectionEndColumn

    private fun handleY(screen: TerminalScreen, isStart: Boolean) =
        top(screen) + painter.rowHeight * ((if (isStart) screen.selectionStartRow else screen.selectionEndRow) + 1f)

    /** Takes a handle of the selection. Returns the way from the touch to the text at the handle. */
    fun grabAt(x: Float, y: Float): Pair<Float, Float>? {
        val screen = screen ?: return null
        if (!screen.hasSelection || isMouseSelection) return null
        for (isStart in listOf(false, true)) {
            val tipX = handleX(screen, isStart)
            val tipY = handleY(screen, isStart)
            val middle = tipX + (if (isStart) -11 else 11) * density
            if (x in middle - 24 * density..middle + 24 * density && y in tipY - 8 * density..tipY + 40 * density) {
                screen.grab(isStart)
                return tipX - x to tipY - painter.rowHeight / 2f - y
            }
        }
        return null
    }

    fun select(x: Float, y: Float, unit: Int) {
        val screen = screen ?: return
        isMouseSelection = unit == TerminalScreen.LETTER
        screen.select(rowAt(y), columnAt(x), unit)
        invalidate()
    }

    fun selectTo(x: Float, y: Float) {
        screen?.selectTo(rowAt(y), columnAt(x))
        invalidate()
    }

    fun clearSelection() {
        screen?.clearSelection()
        invalidate()
    }

    fun selectionBounds(out: Rect) {
        val screen = screen ?: return out.set(0, 0, width, height)
        if (!screen.hasSelection) {
            out.set(pointerX.toInt(), pointerY.toInt(), pointerX.toInt() + 1, pointerY.toInt() + 1)
            return
        }
        val isOneRow = screen.selectionStartRow == screen.selectionEndRow
        val from = handleX(screen, isStart = true).toInt()
        val to = handleX(screen, isStart = false).toInt()
        out.set(
            if (isOneRow) from else 0,
            (handleY(screen, isStart = true) - painter.rowHeight).toInt().coerceIn(0, height),
            if (isOneRow) max(to, from + 1) else width,
            // Below the handle, so that the menu does not cover it.
            (handleY(screen, isStart = false) + 24 * density).toInt().coerceIn(0, height),
        )
    }

    fun showMenu() = menu.show()

    fun hideMenu() = menu.hide()

    val canPaste get() = clipboard.hasPrimaryClip()

    fun runMenuItem(id: Int): Boolean {
        when (id) {
            android.R.id.copy -> copy()
            android.R.id.paste, android.R.id.pasteAsPlainText -> paste()
            android.R.id.selectAll -> {
                isMouseSelection = false
                screen?.selectAll()
                invalidate()
            }
            R.id.open_link -> touchedLink?.let { onLink?.invoke(it) {} }
            R.id.ask_agent -> onAskAgent?.invoke()
            else -> return false
        }
        return true
    }

    private fun copy() {
        val screen = screen ?: return
        if (!screen.hasSelection) return
        val text = screen.selectedText()
        if (text.length > MAX_COPY) {
            Toast.makeText(context, R.string.selection_too_long, Toast.LENGTH_LONG).show()
            return
        }
        clipboard.setPrimaryClip(ClipData.newPlainText(null, text))
        clearSelection()
    }

    private fun paste() {
        val clip = clipboard.primaryClip?.takeIf { it.itemCount > 0 } ?: return
        val text = clip.getItemAt(0).coerceToText(context)?.toString().orEmpty()
        val session = session ?: return
        val screen = screen ?: return
        if (text.isEmpty()) return
        screen.refresh()
        if (!screen.hasBracketedPaste && text.any { it == '\n' || it == '\r' }) {
            session.pasteQuestion = text
        } else {
            pasteNow(text)
        }
    }

    fun pasteNow(text: String) {
        val screen = screen ?: return
        type(screen.paste(text))
    }

    // Links and mouse

    fun touchLinkAt(x: Float, y: Float) {
        pointerX = x
        pointerY = y
        touchedLink = screen?.link(rowAt(y), cellAt(x))
    }

    /** False when there is none. */
    fun openLinkAt(x: Float, y: Float): Boolean {
        val screen = screen ?: return false
        // Behind the end of the line there is no link.
        val link = screen.link(rowAt(y), cellAt(x)) ?: return false
        val open = onLink ?: return false
        open(link) { showKeyboard() }
        return true
    }

    fun press(button: Int, x: Float, y: Float) = sendMouse(TerminalScreen.PRESS, button, x, y)

    fun drag(x: Float, y: Float) = sendMouse(TerminalScreen.MOVE, TerminalScreen.LEFT, x, y)

    fun release(button: Int, x: Float, y: Float) = sendMouse(TerminalScreen.RELEASE, button, x, y)

    private fun sendMouse(action: Int, button: Int, x: Float, y: Float) {
        val screen = screen ?: return
        session?.send(screen.mouse(action, button, max(0, rowAt(y)), cellAt(x), 0))
    }

    // Typing

    private fun type(bytes: ByteArray) {
        val screen = screen ?: return
        if (bytes.isEmpty()) return
        if (screen.hasSelection) {
            hideMenu()
            screen.clearSelection()
        }
        screen.refresh()
        if (screen.scrolled > 0 || pixels > 0) scrollToEnd()
        isCursorOn = true
        session?.send(bytes)
        invalidate()
    }

    override fun typeText(text: String) {
        type(screen?.text(text, 0) ?: return)
    }

    fun typeKey(key: TerminalKey, times: Int) {
        val screen = screen ?: return
        if (times <= 0) return
        val one = screen.key(key, 0)
        val all = ByteArray(one.size * times)
        for (index in 0 until times) one.copyInto(all, index * one.size)
        type(all)
    }

    override fun pressKey(event: KeyEvent) {
        rootView.dispatchKeyEvent(event)
    }

    override fun restartInput() = inputMethods.restartInput(this)

    fun showKeyboard() {
        requestFocus()
        if (!inputMethods.showSoftInput(this, 0)) post { inputMethods.showSoftInput(this, 0) }
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (screen == null) return null
        outAttrs.inputType = InputType.TYPE_NULL
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_ENTER_ACTION or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        return TerminalInput(this)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val screen = screen ?: return super.onKeyDown(keyCode, event)
        if (event.isSystem) return super.onKeyDown(keyCode, event)
        val shift = event.isShiftPressed
        val ctrl = event.isCtrlPressed
        if (runShortcut(keyCode, ctrl, shift)) return true
        val key = terminalKey(keyCode)
        if (key != null) {
            type(screen.key(key, modifiers(shift, event.isAltPressed, ctrl)))
            return true
        }
        val typed = event.unicodeChar
        // The right Alt key makes characters such as € on many layouts.
        val isComposed = event.metaState and KeyEvent.META_ALT_RIGHT_ON != 0 && typed != 0 && !ctrl
        if (!isComposed && (ctrl || event.isAltPressed)) {
            val held = KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK
            val letter = event.getUnicodeChar(event.metaState and held.inv())
            if (letter == 0 || letter and KeyCharacterMap.COMBINING_ACCENT != 0) return super.onKeyDown(keyCode, event)
            val text = String(Character.toChars(letter))
            type(screen.text(text, modifiers(shift, event.isAltPressed, ctrl)))
            return true
        }
        if (typed and KeyCharacterMap.COMBINING_ACCENT != 0) {
            accent = typed and KeyCharacterMap.COMBINING_ACCENT_MASK
            return true
        }
        if (typed == 0) return super.onKeyDown(keyCode, event)
        val combined = if (accent != 0) KeyCharacterMap.getDeadChar(accent, typed) else 0
        accent = 0
        typeText(String(Character.toChars(if (combined != 0) combined else typed)))
        return true
    }

    private fun modifiers(shift: Boolean, alt: Boolean, ctrl: Boolean) =
        (if (shift) SHIFT else 0) or (if (alt) ALT else 0) or (if (ctrl) CTRL else 0)

    /** The few keys that are for the terminal itself. */
    private fun runShortcut(keyCode: Int, ctrl: Boolean, shift: Boolean): Boolean {
        if (!shift) return false
        val page = max(1, height - painter.rowHeight)
        when {
            ctrl && keyCode == KeyEvent.KEYCODE_C -> copy()
            ctrl && keyCode == KeyEvent.KEYCODE_V -> paste()
            !ctrl && keyCode == KeyEvent.KEYCODE_INSERT -> paste()
            !ctrl && screen?.isFullScreen == false && keyCode == KeyEvent.KEYCODE_PAGE_UP -> scrollHistory(page)
            !ctrl && screen?.isFullScreen == false && keyCode == KeyEvent.KEYCODE_PAGE_DOWN -> scrollHistory(-page)
            else -> return false
        }
        return true
    }

    // The rest of a view

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean = touch.onTouch(event)

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_CLASS_POINTER) || event.actionMasked != MotionEvent.ACTION_SCROLL) {
            return super.onGenericMotionEvent(event)
        }
        val factor = ViewConfiguration.get(context).scaledVerticalScrollFactor
        stopScrolling()
        val rows = event.getAxisValue(MotionEvent.AXIS_VSCROLL) * factor / painter.rowHeight
        // Whole rows, so that a wheel never leaves half a line.
        val whole = if (rows > 0) max(1, min(rows.roundToInt(), 10)) else min(-1, max(rows.roundToInt(), -10))
        scrollAt((whole * painter.rowHeight).toFloat(), event.x, event.y)
        return true
    }

    override fun onResolvePointerIcon(event: MotionEvent, pointerIndex: Int): PointerIcon =
        PointerIcon.getSystemIcon(context, PointerIcon.TYPE_TEXT)

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        onActiveChanged()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (isFocused) onActiveChanged()
    }

    private fun onActiveChanged() {
        isCursorOn = true
        screen?.let { session?.send(it.focus(isFocused && hasWindowFocus())) }
        invalidate()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(blink)
        removeCallbacks(hideScrollbar)
        touch.cancel()
        hideMenu()
    }

    companion object {
        const val DEFAULT_SIZE = 12f
        const val MIN_SIZE = 6f
        const val MAX_SIZE = 32f
        private const val BLINK_MS = 500L
        private const val SCROLLBAR_MS = 800L
        private const val MAX_COPY = 250_000
    }
}
