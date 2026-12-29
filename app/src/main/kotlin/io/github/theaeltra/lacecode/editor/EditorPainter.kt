package io.github.theaeltra.lacecode.editor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import androidx.compose.ui.graphics.toArgb
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.theme.TokenColors
import io.github.theaeltra.lacecode.theme.WorkbenchColors
import kotlin.math.ceil

/** Draws rows of the text grid. Allocates nothing while drawing. */
internal class EditorPainter(context: Context, colors: WorkbenchColors, tokens: TokenColors) {
    private class Style(val color: Int, val bold: Boolean, val italic: Boolean, val underline: Boolean)

    private val styles = NativeEditor.styles().split('\n').map { scope ->
        val style = tokens[scope]
        Style(style.color.toArgb(), style.bold, style.italic, style.underline)
    }.toTypedArray()

    private val background = colors["editor.background"].toArgb()
    private val currentLine = colors["editor.lineHighlightBackground"].toArgb()
    private val selection = colors["editor.selectionBackground"].toArgb()
    private val foreground = colors["editor.foreground"].toArgb()
    private val caret = colors["editorCursor.foreground"].toArgb()
    private val number = colors["editorLineNumber.foreground"].toArgb()
    private val activeNumber = colors["editorLineNumber.activeForeground"].toArgb()
    private val guide = colors["editorIndentGuide.background1"].toArgb()
    private val match = colors["editor.findMatchHighlightBackground"].toArgb()
    private val currentMatch = colors["editor.findMatchBackground"].toArgb()
    private val bracket = colors["editorBracketMatch.border"].toArgb()
    private val foldArrow = colors["editorGutter.foldingControlForeground"].toArgb()
    private val added = colors["editorGutter.addedBackground"].toArgb()
    private val changed = colors["editorGutter.modifiedBackground"].toArgb()
    private val removed = colors["editorGutter.deletedBackground"].toArgb()
    private val handle = colors["focusBorder"].toArgb()
    private val problems = intArrayOf(
        colors["editorError.foreground"].toArgb(),
        colors["editorWarning.foreground"].toArgb(),
        colors["editorInfo.foreground"].toArgb(),
        colors["descriptionForeground"].toArgb(),
    )

    /** Lies over text that is not used. */
    private val veil = (background and 0xFFFFFF) or (0x66 shl 24)
    private val scrollbar = colors["scrollbarSlider.background"].toArgb()

    private val density = context.resources.displayMetrics.density
    private val gutterStart = 8 * density
    /** Holds the arrows that fold. */
    private val gutterEnd = 20 * density
    private val caretWidth = 2 * density
    private val handleRadius = 11 * density

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = context.resources.getFont(R.font.jetbrains_mono)
        isSubpixelText = true
        isLinearText = true
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val digits = CharArray(10)
    private val wedge = Path()
    private val wave = Path()
    private var baseline = 0f

    /** Width of one cell. */
    var cell = 1f
        private set
    var rowHeight = 1
        private set

    /** In pixels. */
    var textSize = 0f
        set(value) {
            if (field == value) return
            field = value
            textPaint.textSize = value
            cell = textPaint.measureText("0")
            val font = textPaint.fontMetrics
            rowHeight = ceil(value * ROW_HEIGHT).toInt().coerceAtLeast(1)
            baseline = (rowHeight - font.descent - font.ascent) / 2
        }

    /** Where the text starts when it is not scrolled sideways. */
    fun gutter(lineCount: Int): Float {
        var digits = 2
        var rest = lineCount / 100
        while (rest > 0) {
            digits++
            rest /= 10
        }
        return gutterStart + digits * cell + gutterEnd
    }

    /**
     * Draws the fetched rows of [document]. [top] is where row [first] starts and
     * [textLeft] where cell 0 is. Text stays right of [gutter]. [cursors] tells
     * whether the cursors besides the main one are visible right now.
     */
    fun draw(
        canvas: Canvas,
        document: EditorDocument,
        first: Int,
        top: Float,
        textLeft: Float,
        gutter: Float,
        width: Float,
        height: Float,
        cursors: Boolean,
        notes: Map<Int, List<LineNote>>,
    ) {
        canvas.drawColor(background)
        val data = document.rows
        val caretLine = if (document.hasSelection) -1 else lineOfRow(data, document.caretRow - first)

        // A match that was just found is the selection.
        val isMatch = document.matchIndex >= 0 && document.cursorCount == 1
        val selected = if (isMatch) currentMatch else selection
        val step = maxOf(1, document.indentWidth) * cell

        canvas.save()
        canvas.clipRect(gutter - caretWidth, 0f, width, height)
        var y = top
        var i = 0
        while (i + ROW <= data.size) {
            val line = data[i]
            if (line == caretLine) fill(canvas, currentLine, gutter - caretWidth, y, width, y + rowHeight)
            val flags = data[i + 1]
            val composedFrom = data[i + 2]
            val composedTo = data[i + 3]
            val guides = textLeft + data[i + 4] * cell
            val marks = data[i + MARKS]
            val runs = data[i + RUNS]
            i += ROW
            val firstMark = i
            repeat(marks) {
                val from = textLeft + data[i] * cell
                val to = textLeft + data[i + 1] * cell
                when (data[i + 2]) {
                    SELECTION -> fill(canvas, selected, from, y, to, y + rowHeight)
                    MATCH -> fill(canvas, match, from, y, to, y + rowHeight)
                    BRACKET -> outline(canvas, from, y, to, y + rowHeight)
                    CURSOR -> if (cursors) drawCaret(canvas, from, y)
                }
                i += MARK
            }
            var x = textLeft
            while (x < guides) {
                fill(canvas, guide, x, y, x + density, y + rowHeight)
                x += step
            }
            var end = textLeft
            repeat(runs) {
                drawRun(canvas, document.text, data, i, textLeft, y + baseline)
                end = textLeft + (data[i] + data[i + 1]) * cell
                i += RUN
            }
            for (mark in firstMark until firstMark + marks * MARK step MARK) {
                val kind = data[mark + 2]
                if (kind < ERROR) continue
                val from = textLeft + data[mark] * cell
                val to = textLeft + data[mark + 1] * cell
                if (kind == UNUSED) {
                    fill(canvas, veil, from, y, to, y + rowHeight)
                } else {
                    drawWave(canvas, problems[kind - ERROR], from, to, y + rowHeight - density)
                }
            }
            if (flags and FOLDED != 0 && flags and LAST != 0) drawFolded(canvas, end + cell / 2, y)
            if (flags and LAST != 0 && notes.isNotEmpty()) notes[line]?.let { drawNotes(canvas, it, end + 4 * cell, y + baseline) }
            if (composedFrom >= 0) {
                val bottom = y + rowHeight - density
                fill(canvas, foreground, textLeft + composedFrom * cell, bottom - density, textLeft + composedTo * cell, bottom)
            }
            y += rowHeight
        }
        canvas.restore()

        drawNumbers(canvas, data, top, gutter, lineOfRow(data, document.caretRow - first))
    }

    private fun lineOfRow(data: IntArray, row: Int): Int {
        if (row < 0) return -1
        var i = 0
        var left = row
        while (i + ROW <= data.size) {
            if (left == 0) return data[i]
            left--
            i = next(data, i)
        }
        return -1
    }

    private fun next(data: IntArray, row: Int) = row + ROW + data[row + MARKS] * MARK + data[row + RUNS] * RUN

    /** The line whose fold arrow is at [x] in this fetched row, or -1. */
    fun foldAt(data: IntArray, row: Int, x: Float, gutter: Float): Int {
        if (x < gutter - gutterEnd - 6 * density || x > gutter) return -1
        val i = find(data, row)
        return if (i >= 0 && hasArrow(data[i + 1])) data[i] else -1
    }

    /** The line whose mark of a change is at [x] in this fetched row, or -1. */
    fun changeAt(data: IntArray, row: Int, x: Float, gutter: Float): Int {
        if (x > minOf(20 * density, gutter - gutterEnd)) return -1
        val i = find(data, row)
        return if (i >= 0 && data[i + 1] and CHANGES != 0) data[i] else -1
    }

    /** Where this fetched row begins in [data], or -1. */
    private fun find(data: IntArray, row: Int): Int {
        var i = 0
        var left = row
        while (i + ROW <= data.size && left > 0) {
            left--
            i = next(data, i)
        }
        return if (i + ROW <= data.size) i else -1
    }

    private fun hasArrow(flags: Int) = flags and FIRST != 0 && flags and (FOLDABLE or FOLDED) != 0

    private fun drawRun(canvas: Canvas, text: String, data: IntArray, at: Int, textLeft: Float, y: Float) {
        val start = data[at + 2]
        val end = start + data[at + 3]
        val style = styles[data[at + 4]]
        textPaint.color = style.color
        textPaint.isFakeBoldText = style.bold
        textPaint.isUnderlineText = style.underline
        textPaint.textSkewX = if (style.italic) ITALIC else 0f
        val x = textLeft + data[at] * cell
        val kind = data[at + 5]
        if (kind != SINGLE && kind != SHAPED) {
            canvas.drawText(text, start, end, x, y, textPaint)
            return
        }
        // These come from other fonts, so their width has to be fitted to the grid.
        val room = data[at + 1] * cell
        val measured = textPaint.measureText(text, start, end)
        if (measured > room) {
            textPaint.textScaleX = room / measured
            canvas.drawText(text, start, end, x, y, textPaint)
            textPaint.textScaleX = 1f
        } else {
            val shift = if (kind == SINGLE) (room - measured) / 2 else 0f
            canvas.drawText(text, start, end, x + shift, y, textPaint)
        }
    }

    private fun drawNumbers(canvas: Canvas, data: IntArray, top: Float, gutter: Float, caretLine: Int) {
        textPaint.isFakeBoldText = false
        textPaint.isUnderlineText = false
        textPaint.textSkewX = 0f
        var y = top + baseline
        var i = 0
        while (i + ROW <= data.size) {
            val flags = data[i + 1]
            if (flags and CHANGES != 0) drawChange(canvas, flags, y - baseline)
            if (hasArrow(flags)) drawArrow(canvas, gutter - gutterEnd / 2, y - baseline + rowHeight / 2f, flags and FOLDED != 0)
            if (flags and FIRST != 0) {
                var rest = data[i] + 1
                var from = digits.size
                do {
                    digits[--from] = '0' + rest % 10
                    rest /= 10
                } while (rest > 0)
                val count = digits.size - from
                textPaint.color = if (data[i] == caretLine) activeNumber else number
                canvas.drawText(digits, from, count, gutter - gutterEnd - count * cell, y, textPaint)
            }
            y += rowHeight
            i = next(data, i)
        }
    }

    /** A bar beside a new or changed line, or a wedge where lines are gone. */
    private fun drawChange(canvas: Canvas, flags: Int, y: Float) {
        val left = 2 * density
        if (flags and (ADDED or CHANGED) != 0) {
            fill(canvas, if (flags and ADDED != 0) added else changed, left, y, left + 3 * density, y + rowHeight)
            return
        }
        val edge = if (flags and REMOVED_ABOVE != 0) y else y + rowHeight
        val half = 4 * density
        wedge.rewind()
        wedge.moveTo(left, edge - half)
        wedge.lineTo(left + 6 * density, edge)
        wedge.lineTo(left, edge + half)
        wedge.close()
        fill.color = removed
        canvas.drawPath(wedge, fill)
    }

    private fun drawArrow(canvas: Canvas, x: Float, y: Float, isFolded: Boolean) {
        val long = 4 * density
        val short = 2 * density
        stroke.color = foldArrow
        stroke.strokeWidth = 1.5f * density
        if (isFolded) {
            canvas.drawLine(x - short, y - long, x + short, y, stroke)
            canvas.drawLine(x + short, y, x - short, y + long, stroke)
        } else {
            canvas.drawLine(x - long, y - short, x, y + short, stroke)
            canvas.drawLine(x, y + short, x + long, y - short, stroke)
        }
    }

    /** Three dots stand for the hidden lines. */
    private fun drawFolded(canvas: Canvas, x: Float, y: Float) {
        val middle = y + rowHeight / 2f
        outline(canvas, x, middle - cell / 2, x + 2 * cell, middle + cell / 2)
        fill.color = foldArrow
        for (dot in 1..3) canvas.drawCircle(x + dot * cell / 2, middle, density, fill)
    }

    private fun drawNotes(canvas: Canvas, notes: List<LineNote>, from: Float, y: Float) {
        textPaint.isFakeBoldText = false
        textPaint.isUnderlineText = false
        var x = from
        for (note in notes) {
            textPaint.color = note.color ?: problems.last()
            textPaint.textSkewX = if (note.isItalic) ITALIC else 0f
            canvas.drawText(note.text, x, y, textPaint)
            x += textPaint.measureText(note.text) + cell
        }
    }

    private fun outline(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float) {
        val half = density / 2
        stroke.color = bracket
        stroke.strokeWidth = density
        canvas.drawRect(left + half, top + half, right - half, bottom - half, stroke)
    }

    fun drawCaret(canvas: Canvas, x: Float, top: Float) =
        fill(canvas, caret, x - caretWidth / 2, top, x + caretWidth / 2, top + rowHeight)

    /** A drop whose tip is at [x], [y]: left of it, right of it, or centered below. */
    fun drawHandle(canvas: Canvas, x: Float, y: Float, side: HandleSide) {
        canvas.save()
        canvas.translate(x, y)
        when (side) {
            HandleSide.Start -> canvas.scale(-1f, 1f)
            HandleSide.End -> Unit
            HandleSide.Caret -> canvas.rotate(45f)
        }
        fill.color = handle
        canvas.drawCircle(handleRadius, handleRadius, handleRadius, fill)
        canvas.drawRect(0f, 0f, handleRadius, handleRadius, fill)
        canvas.restore()
    }

    fun drawScrollbar(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float) =
        fill(canvas, scrollbar, left, top, right, bottom)

    private fun drawWave(canvas: Canvas, color: Int, from: Float, to: Float, bottom: Float) {
        val step = 2.5f * density
        val height = 2 * density
        wave.rewind()
        wave.moveTo(from, bottom)
        var x = from
        var isUp = true
        while (x < to) {
            x += step
            wave.lineTo(x, if (isUp) bottom - height else bottom)
            isUp = !isUp
        }
        stroke.color = color
        stroke.strokeWidth = density
        canvas.save()
        canvas.clipRect(from, bottom - height - density, to, bottom + density)
        canvas.drawPath(wave, stroke)
        canvas.restore()
    }

    private fun fill(canvas: Canvas, color: Int, left: Float, top: Float, right: Float, bottom: Float) {
        fill.color = color
        canvas.drawRect(left, top, right, bottom, fill)
    }

    private companion object {
        // The layout of `Rows` in `crates/lace-editor/src/rows.rs`.
        const val ROW = 7
        const val MARKS = 5
        const val RUNS = 6
        const val MARK = 3
        const val RUN = 6
        const val FIRST = 1
        const val FOLDABLE = 2
        const val FOLDED = 4
        const val LAST = 8
        const val ADDED = 16
        const val CHANGED = 32
        const val REMOVED_ABOVE = 64
        const val REMOVED_BELOW = 128
        const val CHANGES = ADDED or CHANGED or REMOVED_ABOVE or REMOVED_BELOW
        const val SELECTION = 0
        const val MATCH = 1
        const val BRACKET = 2
        const val CURSOR = 3
        const val ERROR = 4
        const val UNUSED = 8
        const val SINGLE = 2
        const val SHAPED = 3

        const val ROW_HEIGHT = 1.4f
        const val ITALIC = -0.2f
    }
}

internal enum class HandleSide { Start, End, Caret }
