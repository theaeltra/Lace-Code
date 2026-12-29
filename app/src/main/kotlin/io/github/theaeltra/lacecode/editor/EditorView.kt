package io.github.theaeltra.lacecode.editor

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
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
import io.github.theaeltra.lacecode.theme.TokenColors
import io.github.theaeltra.lacecode.theme.WorkbenchColors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Where a view was scrolled to: the text at the top and the pixels of its row
 * that are above the edge. It still fits after the text wrapped differently.
 */
internal data class ScrollPlace(val position: Int, val hidden: Int, val x: Int)

/**
 * Shows an [EditorDocument] and sends keyboard, touch, and clipboard input to it.
 * The document keeps the text and the grid, this view keeps the scroll position.
 */
@SuppressLint("ViewConstructor")
internal class EditorView(context: Context, colors: WorkbenchColors, tokens: TokenColors) :
    View(context),
    KeyTarget,
    SuggestionHost {
    private val painter = EditorPainter(context, colors, tokens)
    private val inputMethods = context.getSystemService(InputMethodManager::class.java)
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private val density = resources.displayMetrics.density
    private val textPadding = 8 * density
    private val scroller = OverScroller(context)
    private val menu = EditorMenu(this)
    private val touch = EditorTouch(this)
    private val styled = Runnable {
        document?.sync()
        onStyled?.invoke()
    }
    private val onHighlighted: () -> Unit = {
        postInvalidateOnAnimation()
        removeCallbacks(styled)
        post(styled)
    }
    private val blink = Runnable {
        caretOn = !caretOn
        invalidate()
        scheduleBlink()
    }
    private val hideScrollbar = Runnable { invalidate() }

    private var connection: EditorInputConnection? = null
    private var epoch = 0L
    private var columns = UNKNOWN
    private var gutter = 0f
    private var offsetX = 0
    private var offsetY = 0
    private var caretOn = true
    private var accent = 0
    private var scrollbarUntil = 0L

    /** Waits for the first layout. */
    private var wantedPlace: ScrollPlace? = null

    /** Handles belong to touch. They go away with the first key. */
    private var handles = false

    /** Called after each change of the text or the selection. */
    var onChanged: (() -> Unit)? = null

    /** The mark of a changed line was tapped. */
    var onChangeTapped: (() -> Unit)? = null

    /** The selection should go to the agent. */
    var onAskAgent: (() -> Unit)? = null

    /** Called when there are new colors or symbols. */
    var onStyled: (() -> Unit)? = null

    /** Nanoseconds from an edit until its frame was handed over. Needs Android 10. */
    var onEditDrawn: ((Long) -> Unit)? = null

    /** Gets text from the keyboard first. True when it was used for something else. */
    var interceptText: ((String) -> Boolean)? = null

    /** Gets the Escape key when there are no more cursors to give up. */
    var interceptEscape: (() -> Boolean)? = null

    /** Asked by the Tab key. True when the text before the cursor became a snippet. */
    var expandSnippet: (() -> Boolean)? = null

    /** Gets every key first. True when it was used. */
    var interceptKey: ((KeyEvent) -> Boolean)? = null

    /** Called when the text moved below the view without a change. */
    var onMoved: (() -> Unit)? = null

    /** The items of the menu that need a language server and work now. */
    var languageItems: Set<Int> = emptySet()
    var onLanguageItem: ((Int) -> Unit)? = null

    /** By line, from 0. */
    var notes: Map<Int, List<LineNote>> = emptyMap()
        set(value) {
            field = value
            invalidate()
        }

    /** Whether a tap adds a cursor. */
    var addsCursor: (() -> Boolean)? = null

    var document: EditorDocument? = null
        set(value) {
            if (field === value) return
            release(field)
            field = value
            offsetX = 0
            offsetY = 0
            columns = UNKNOWN
            handles = false
            menu.hide()
            stopScrolling()
            wantedPlace = null
            epoch = value?.epoch ?: 0
            if (isAttachedToWindow) value?.onHighlighted = onHighlighted
            relayout()
            showCaret()
            inputMethods.restartInput(this)
            invalidate()
        }

    var wrap = true
        set(value) {
            if (field == value) return
            field = value
            offsetX = 0
            relayout()
            invalidate()
        }

    /** Null without a document or before the first layout. */
    val place: ScrollPlace?
        get() {
            val document = document ?: return null
            if (columns == UNKNOWN || document.rowCount == 0) return wantedPlace
            val row = (offsetY / rowHeight).coerceIn(0, document.rowCount - 1)
            return ScrollPlace(document.positionAt(row, 0f), offsetY - row * rowHeight, offsetX)
        }

    /** Shows [document] where it was left. */
    fun show(document: EditorDocument?, place: ScrollPlace?) {
        if (this.document === document) return
        this.document = document
        if (place == null) return
        wantedPlace = place
        applyPlace()
    }

    private fun applyPlace() {
        val place = wantedPlace ?: return
        val document = document ?: return
        if (width == 0 || height == 0) return
        wantedPlace = null
        offsetY = document.rowOf(place.position) * rowHeight + place.hidden
        offsetX = place.x
        clampOffsets()
        invalidate()
    }

    /** Shows a document that was changed from outside this view. */
    fun refresh() = edit(follow = false) {}

    /** Ends the word being typed, so that the next key arrives alone. */
    override fun restartInput() {
        val document = document ?: return
        edit(follow = false) { document.run(Command.FinishComposing) }
        inputMethods.restartInput(this)
    }

    override fun pressKey(event: KeyEvent) {
        rootView.dispatchKeyEvent(event)
    }

    override fun typeText(text: String) = edit(follow = true) { document?.insert(text) }

    /** Puts the cursor where a compiler message points. Both numbers start at 1. */
    fun goTo(line: Int, column: Int) {
        val document = document ?: return
        wantedPlace = null
        edit(follow = true) {
            val position = document.positionOf(line, column)
            document.select(position, position)
        }
    }

    override val rowHeight get() = painter.rowHeight
    override val shownHeight get() = height
    override val typedText get() = document
    val hasScrollbar get() = maxOffsetY > 0 && SystemClock.uptimeMillis() < scrollbarUntil

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        defaultFocusHighlightEnabled = false
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
        painter.textSize = sp(DEFAULT_SIZE)
    }

    // Layout and scrolling

    private val textLeft get() = gutter - offsetX
    private val textWidth get() = max(1f, width - gutter - textPadding)

    /** The last row can be scrolled up to the middle of the view. */
    private val maxOffsetY: Int
        get() = max(0, (document?.rowCount ?: 0) * rowHeight - height / 2)

    private val maxOffsetX: Int
        get() {
            val document = document ?: return 0
            if (wrap) return 0
            return max(0, ((document.width + SIDE_CELLS) * painter.cell - textWidth).toInt())
        }

    /** Wraps to the current size. The text at [anchorY] stays where it is. */
    private fun relayout(anchorY: Float = 0f) {
        val document = document ?: return
        if (width == 0) return
        gutter = painter.gutter(document.lineCount)
        val wanted = if (wrap) max(MIN_COLUMNS, (textWidth / painter.cell).toInt()) else 0
        if (wanted != columns) {
            val y = offsetY + anchorY
            val row = (y / rowHeight).toInt().coerceIn(0, max(0, document.rowCount - 1))
            val position = document.positionAt(row, 0f)
            document.wrap(wanted)
            columns = wanted
            offsetY = document.rowOf(position) * rowHeight + (y - row * rowHeight - anchorY).toInt()
        }
        clampOffsets()
    }

    private fun clampOffsets() {
        offsetX = offsetX.coerceIn(0, maxOffsetX)
        offsetY = offsetY.coerceIn(0, maxOffsetY)
    }

    /** Scrolls by pixels. False when it was already at the end. */
    fun moveBy(dx: Int, dy: Int): Boolean {
        val oldX = offsetX
        val oldY = offsetY
        offsetX += dx
        offsetY += dy
        clampOffsets()
        if (offsetX == oldX && offsetY == oldY) return false
        onScrolled()
        invalidate()
        return true
    }

    private fun onScrolled() {
        scrollbarUntil = SystemClock.uptimeMillis() + SCROLLBAR_MS
        removeCallbacks(hideScrollbar)
        postDelayed(hideScrollbar, SCROLLBAR_MS + 20)
        menu.hideWhileScrolling()
        onMoved?.invoke()
    }

    fun fling(velocityX: Int, velocityY: Int) {
        scroller.fling(offsetX, offsetY, velocityX, velocityY, 0, maxOffsetX, 0, maxOffsetY)
        postInvalidateOnAnimation()
    }

    /** True when it was moving. */
    fun stopScrolling(): Boolean {
        val moving = !scroller.isFinished
        scroller.forceFinished(true)
        return moving
    }

    override fun computeScroll() {
        if (!scroller.computeScrollOffset()) return
        offsetX = scroller.currX
        offsetY = scroller.currY
        clampOffsets()
        onScrolled()
        postInvalidateOnAnimation()
    }

    private fun showCaret() {
        val document = document ?: return
        if (height == 0) return
        val oldX = offsetX
        val oldY = offsetY
        val top = document.caretRow * rowHeight
        val margin = min(rowHeight, max(0, height - rowHeight) / 2)
        if (top - margin < offsetY) offsetY = top - margin
        if (top + rowHeight + margin > offsetY + height) offsetY = top + rowHeight + margin - height
        val x = (document.caretColumn * painter.cell).toInt()
        val side = (SIDE_CELLS * painter.cell).toInt()
        if (x - side < offsetX) offsetX = x - side
        if (x + side > offsetX + textWidth) offsetX = (x + side - textWidth).toInt()
        clampOffsets()
        if (offsetX != oldX || offsetY != oldY) stopScrolling()
    }

    private fun isCaretVisible(viewHeight: Int): Boolean {
        val top = (document ?: return false).caretRow * rowHeight - offsetY
        return top >= 0 && top + rowHeight <= viewHeight
    }

    override fun onSizeChanged(newWidth: Int, newHeight: Int, oldWidth: Int, oldHeight: Int) {
        val keepCaret = oldHeight == 0 || (isFocused && isCaretVisible(oldHeight))
        relayout()
        if (wantedPlace != null) applyPlace() else if (keepCaret) showCaret()
        onMoved?.invoke()
    }

    // Zoom: the text grows at once, wrapping follows when the fingers leave.

    /** In sp. */
    var fontSize: Float
        get() = size
        set(value) {
            if (value == size) return
            resize(value, textLeft.toFloat(), 0f)
            relayout()
            invalidate()
        }

    /** Told once a pinch has ended. */
    var onZoomed: ((Float) -> Unit)? = null

    // Kept in sp, because Android does not scale large text by the same factor as small text.
    private var size = DEFAULT_SIZE

    /** Changes the text size by [factor] and keeps the text at this point in place. */
    fun zoom(factor: Float, focusX: Float, focusY: Float) = resize(size * factor, focusX, focusY)

    private fun resize(value: Float, focusX: Float, focusY: Float) {
        val document = document
        if (document == null) {
            size = value.coerceIn(MIN_SIZE, MAX_SIZE)
            painter.textSize = sp(size)
            return
        }
        val row = (offsetY + focusY) / rowHeight
        val column = (focusX - textLeft) / painter.cell
        size = value.coerceIn(MIN_SIZE, MAX_SIZE)
        painter.textSize = sp(size)
        gutter = painter.gutter(document.lineCount)
        offsetY = (row * rowHeight - focusY).toInt()
        offsetX = (column * painter.cell + gutter - focusX).toInt()
        clampOffsets()
        invalidate()
    }

    fun endZoom(focusY: Float) {
        size = (size * 2).roundToInt() / 2f
        painter.textSize = sp(size)
        relayout(focusY)
        invalidate()
        onZoomed?.invoke(size)
    }

    private fun sp(size: Float) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size, resources.displayMetrics)

    // Places

    fun isInGutter(x: Float) = x < gutter - textPadding

    fun positionAt(x: Float, y: Float): Int {
        val document = document ?: return 0
        val row = Math.floorDiv(y.toInt() + offsetY, rowHeight)
        if (row >= document.rowCount) return document.positionAt(document.rowCount - 1, Float.MAX_VALUE)
        return document.positionAt(max(0, row), max(0f, (x - textLeft) / painter.cell))
    }

    /** Tells about a tap on the mark of a changed line. */
    fun changeAt(x: Float, y: Float): Boolean {
        val document = document ?: return false
        val onChangeTapped = onChangeTapped ?: return false
        val row = (y.toInt() + offsetY) / rowHeight - offsetY / rowHeight
        if (painter.changeAt(document.rows, row, x, gutter) < 0) return false
        onChangeTapped()
        return true
    }

    /** Folds or unfolds when there is an arrow. */
    fun foldAt(x: Float, y: Float): Boolean {
        val document = document ?: return false
        val row = (y.toInt() + offsetY) / rowHeight - offsetY / rowHeight
        val line = painter.foldAt(document.rows, row, x, gutter)
        if (line < 0) return false
        edit(follow = false) { document.toggleFold(line) }
        return true
    }

    override fun xOf(column: Int) = textLeft + column * painter.cell

    override fun topOf(row: Int) = (row * rowHeight - offsetY).toFloat()

    fun scrollToFraction(fraction: Float) {
        moveBy(0, (maxOffsetY * fraction.coerceIn(0f, 1f)).toInt() - offsetY)
        // A thumb that is held stays visible even at the end.
        onScrolled()
    }

    val scrollFraction get() = if (maxOffsetY == 0) 0f else offsetY.toFloat() / maxOffsetY
    val thumbHeight: Float
        get() = min(height.toFloat(), max(48 * density, height.toFloat() * height / (maxOffsetY + height)))

    // Changes

    /** Every change of the text or the selection goes through here. */
    override fun edit(follow: Boolean, action: () -> Unit) {
        val document = document ?: return
        val start = System.nanoTime()
        val version = document.version
        action()
        relayout()
        if (document.version != version) {
            setHandles(false)
            watchEdit(start)
        }
        if (follow) showCaret()
        if (epoch != document.epoch) {
            epoch = document.epoch
            inputMethods.restartInput(this)
        } else {
            reportSelection()
        }
        restartBlink()
        invalidate()
        onChanged?.invoke()
    }

    private fun watchEdit(start: Long) {
        val listener = onEditDrawn ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !isHardwareAccelerated) return
        viewTreeObserver.registerFrameCommitCallback {
            val time = System.nanoTime() - start
            post { listener(time) }
        }
    }

    fun setHandles(shown: Boolean) {
        handles = shown
        if (!shown) menu.hide()
        invalidate()
    }

    fun showMenu() = menu.show()

    fun hideMenu() = menu.hide()

    fun toggleMenu() = if (menu.isShown) menu.hide() else menu.show()

    fun runMenuItem(id: Int): Boolean {
        when (id) {
            android.R.id.cut -> cut()
            android.R.id.copy -> copy()
            android.R.id.paste, android.R.id.pasteAsPlainText -> paste()
            android.R.id.selectAll -> run(KeyAction.Run(Command.SelectAll))
            android.R.id.undo -> run(KeyAction.Run(Command.Undo))
            android.R.id.redo -> run(KeyAction.Run(Command.Redo))
            R.id.next_occurrence -> run(KeyAction.Run(Command.AddNextOccurrence))
            R.id.ask_agent -> onAskAgent?.invoke()
            in LANGUAGE_ITEMS -> onLanguageItem?.invoke(id)
            else -> return false
        }
        return true
    }

    private fun copy(): Boolean {
        val document = document ?: return false
        if (!document.hasSelection) return false
        val isShort = document.selectionEnd - document.selectionStart <= MAX_COPY
        val text = if (isShort) document.selectedText() else null
        if (text == null || text.length > MAX_COPY) {
            Toast.makeText(context, R.string.selection_too_long, Toast.LENGTH_LONG).show()
            return false
        }
        clipboard.setPrimaryClip(ClipData.newPlainText(null, text))
        return true
    }

    private fun cut() {
        val document = document ?: return
        if (copy()) edit(follow = true) { document.delete(Motion.Left) }
    }

    private fun paste() {
        val document = document ?: return
        val clip = clipboard.primaryClip?.takeIf { it.itemCount > 0 } ?: return
        val text = clip.getItemAt(0).coerceToText(context)?.toString().orEmpty()
        if (text.isNotEmpty()) edit(follow = true) { document.paste(text) }
    }

    val canPaste get() = clipboard.hasPrimaryClip()

    fun run(action: KeyAction) {
        val document = document ?: return
        when (action) {
            is KeyAction.Move -> {
                val rows = if (action.page) max(1, height / rowHeight - 1) else 1
                setHandles(false)
                edit(follow = true) { document.move(action.motion, rows, action.extend) }
            }
            is KeyAction.Delete -> edit(follow = true) { document.delete(action.motion) }
            is KeyAction.Run -> {
                val mayExpand = action.command == Command.Tab && !document.isInSnippet &&
                    !document.hasSelection && document.cursorCount == 1
                if (mayExpand && expandSnippet?.invoke() == true) return
                val follow = when (action.command) {
                    Command.SelectAll, Command.SelectOccurrences, Command.ClearMatches -> false
                    else -> true
                }
                edit(follow) { document.run(action.command) }
            }
            KeyAction.Cut -> cut()
            KeyAction.Copy -> copy()
            KeyAction.Paste -> paste()
            KeyAction.ClearSelection -> {
                setHandles(false)
                when {
                    document.cursorCount > 1 || document.isInSnippet -> edit(follow = true) { document.run(Command.SingleCursor) }
                    interceptEscape?.invoke() == true -> Unit
                    document.hasSelection -> edit(follow = false) { document.select(document.head, document.head) }
                }
            }
        }
    }

    // Keyboard

    fun showKeyboard() {
        requestFocus()
        // The keyboard may not know this view yet right after it got the focus.
        if (!inputMethods.showSoftInput(this, 0)) post { inputMethods.showSoftInput(this, 0) }
    }

    override fun onCheckIsTextEditor() = document != null

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val document = document ?: return null
        outAttrs.inputType = EditorInfo.TYPE_CLASS_TEXT or EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_ENTER_ACTION or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        outAttrs.initialSelStart = document.selectionStart
        outAttrs.initialSelEnd = document.selectionEnd
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val window = TextWindow(document, EditorInputConnection.WINDOW, EditorInputConnection.WINDOW)
            if (window != null) outAttrs.setInitialSurroundingSubText(window.text, window.offset)
        }
        return EditorInputConnection(this, document).also { connection = it }
    }

    /** Tells the keyboard where the selection is, once per batch. */
    fun reportSelection() {
        val document = document ?: return
        val connection = connection ?: return
        if (connection.isBatching) return
        connection.monitored()?.let { (token, text) -> inputMethods.updateExtractedText(this, token, text) }
        inputMethods.updateSelection(
            this,
            document.selectionStart,
            document.selectionEnd,
            document.composingStart,
            document.composingEnd,
        )
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val document = document ?: return super.onKeyDown(keyCode, event)
        if (interceptKey?.invoke(event) == true) return true
        val action = keyAction(keyCode, event.isCtrlPressed, event.isShiftPressed, event.isAltPressed)
        if (action != null) {
            run(action)
            return true
        }
        if (event.isCtrlPressed || event.isMetaPressed) return super.onKeyDown(keyCode, event)
        val code = event.unicodeChar
        if (code and KeyCharacterMap.COMBINING_ACCENT != 0) {
            accent = code and KeyCharacterMap.COMBINING_ACCENT_MASK
            return true
        }
        // Alt types only where the layout has another character for it.
        val isShortcut = event.isAltPressed && code == event.getUnicodeChar(0)
        if (code < ' '.code || isShortcut) return super.onKeyDown(keyCode, event)
        val combined = if (accent != 0) KeyCharacterMap.getDeadChar(accent, code) else 0
        accent = 0
        val text = String(Character.toChars(if (combined != 0) combined else code))
        edit(follow = true) { document.insert(text) }
        return true
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (!gainFocus) setHandles(false)
        restartBlink()
        invalidate()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        restartBlink()
        invalidate()
    }

    private fun restartBlink() {
        caretOn = true
        scheduleBlink()
    }

    private fun scheduleBlink() {
        removeCallbacks(blink)
        if (isFocused && hasWindowFocus()) postDelayed(blink, BLINK_MS)
    }

    // Touch and mouse

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent) = document != null && touch.onTouch(event)

    override fun onResolvePointerIcon(event: MotionEvent, pointerIndex: Int): PointerIcon {
        val isText = event.getX(pointerIndex) >= gutter
        return PointerIcon.getSystemIcon(context, if (isText) PointerIcon.TYPE_TEXT else PointerIcon.TYPE_ARROW)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_CLASS_POINTER) || event.actionMasked != MotionEvent.ACTION_SCROLL) {
            return super.onGenericMotionEvent(event)
        }
        val factor = ViewConfiguration.get(context).scaledVerticalScrollFactor
        stopScrolling()
        moveBy(
            (event.getAxisValue(MotionEvent.AXIS_HSCROLL) * factor).toInt(),
            (-event.getAxisValue(MotionEvent.AXIS_VSCROLL) * factor).toInt(),
        )
        return true
    }

    // Drawing

    override fun onDraw(canvas: Canvas) {
        val document = document ?: return
        val first = offsetY / rowHeight
        val count = (offsetY + height - 1) / rowHeight - first + 1
        val fromCell = (offsetX / painter.cell).toInt()
        val toCell = ((offsetX + width - gutter) / painter.cell).toInt() + 2
        document.fetch(first, count, fromCell, toCell)
        painter.draw(
            canvas,
            document,
            first,
            topOf(first),
            textLeft,
            gutter,
            width.toFloat(),
            height.toFloat(),
            cursors = isFocused && caretOn,
            notes = notes,
        )
        if (isFocused && caretOn && xOf(document.caretColumn) >= gutter - 1) {
            painter.drawCaret(canvas, xOf(document.caretColumn), topOf(document.caretRow))
        }
        if (handles) drawHandles(canvas, document)
        if (hasScrollbar) {
            val top = scrollFraction * (height - thumbHeight)
            painter.drawScrollbar(canvas, width - 6 * density, top, width.toFloat(), top + thumbHeight)
        }
        touch.onDrawn()
    }

    private fun drawHandles(canvas: Canvas, document: EditorDocument) {
        if (!document.hasSelection) {
            drawHandle(canvas, document.caretColumn, document.caretRow, HandleSide.Caret)
            return
        }
        val firstRow = document.rowOf(document.selectionStart)
        drawHandle(canvas, document.locatedColumn, firstRow, HandleSide.Start)
        val lastRow = document.rowOf(document.selectionEnd)
        drawHandle(canvas, document.locatedColumn, lastRow, HandleSide.End)
    }

    private fun drawHandle(canvas: Canvas, column: Int, row: Int, side: HandleSide) {
        val y = topOf(row) + rowHeight
        val x = xOf(column)
        if (y > 0 && y <= height && x >= gutter - 1 && x <= width) painter.drawHandle(canvas, x, y, side)
    }

    /** The handle under a finger. */
    fun handleAt(x: Float, y: Float): HandleSide? {
        val document = document ?: return null
        if (!handles) return null
        fun hits(position: Int, side: HandleSide): Boolean {
            val row = document.rowOf(position)
            val shift = when (side) {
                HandleSide.Start -> -11 * density
                HandleSide.End -> 11 * density
                HandleSide.Caret -> 0f
            }
            val centerX = xOf(document.locatedColumn) + shift
            val bottom = topOf(row) + rowHeight
            return x in centerX - 24 * density..centerX + 24 * density &&
                y in bottom - 6 * density..bottom + 42 * density
        }
        if (!document.hasSelection) return HandleSide.Caret.takeIf { hits(document.head, it) }
        return HandleSide.End.takeIf { hits(document.selectionEnd, it) }
            ?: HandleSide.Start.takeIf { hits(document.selectionStart, it) }
    }

    /** Where the menu must not cover the text. */
    fun selectionBounds(out: Rect) {
        val document = document ?: return
        val firstRow = document.rowOf(document.selectionStart)
        val firstX = xOf(document.locatedColumn)
        val lastRow = document.rowOf(document.selectionEnd)
        val lastX = xOf(document.locatedColumn)
        val oneRow = firstRow == lastRow
        val top = topOf(firstRow).toInt().coerceIn(0, height)
        val bottom = (topOf(lastRow) + rowHeight + 24 * density).toInt().coerceIn(top, height)
        val left = (if (oneRow) firstX else gutter).toInt().coerceIn(0, width)
        val right = (if (oneRow) lastX else width.toFloat()).toInt().coerceIn(left, width)
        out.set(left, top, right, bottom)
    }

    // Lifecycle

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        document?.onHighlighted = onHighlighted
    }

    override fun onDetachedFromWindow() {
        release(document)
        removeCallbacks(blink)
        removeCallbacks(hideScrollbar)
        removeCallbacks(styled)
        menu.hide()
        touch.cancel()
        stopScrolling()
        super.onDetachedFromWindow()
    }

    /** After a rotation the new view may already have taken over. */
    private fun release(document: EditorDocument?) {
        if (document?.onHighlighted === onHighlighted) document?.onHighlighted = null
    }

    private companion object {
        const val DEFAULT_SIZE = 13f
        const val MIN_SIZE = 8f
        const val MAX_SIZE = 32f
        const val MIN_COLUMNS = 10
        const val UNKNOWN = -1

        /** Kept free next to the caret when it scrolls sideways. */
        const val SIDE_CELLS = 4
        const val BLINK_MS = 500L
        const val SCROLLBAR_MS = 800L

        /** Android refuses clips of about one megabyte. */
        const val MAX_COPY = 250_000
    }
}
