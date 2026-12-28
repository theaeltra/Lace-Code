package io.github.theaeltra.lacecode.terminal

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import androidx.compose.ui.graphics.toArgb
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.theme.WorkbenchColors
import kotlin.math.ceil
import kotlin.math.roundToInt

private const val BOLD = 1
private const val ITALIC = 2
private const val UNDERLINE = 4
private const val DOUBLE_UNDERLINE = 8
private const val CURLY_UNDERLINE = 16
private const val DOTTED_UNDERLINE = 32
private const val STRIKE = 64
private const val SINGLE = 256
private const val SHAPES = 512
private const val ANY_UNDERLINE = UNDERLINE or DOUBLE_UNDERLINE or CURLY_UNDERLINE or DOTTED_UNDERLINE

/** Draws the rows of a [TerminalScreen]. Nothing is allocated while drawing. */
internal class TerminalPainter(context: Context, colors: WorkbenchColors) : ShapeSink {
    private val density = context.resources.displayMetrics.density
    private val selection = colors["terminal.selectionBackground"].toArgb()
    private val cursor = colors["terminalCursor.foreground"].toArgb()
    private val scrollbar = colors["scrollbarSlider.background"].toArgb()
    private val handle = colors["focusBorder"].toArgb()

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = context.resources.getFont(R.font.jetbrains_mono)
        isSubpixelText = true
        isLinearText = true
    }
    private val fill = Paint()
    private val smooth = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val path = Path()
    private val handleRadius = 11 * density

    var textSize = 0f
        set(value) {
            field = value
            paint.textSize = value
            cell = paint.measureText("0")
            rowHeight = ceil(value * 1.3f).toInt()
            val metrics = paint.fontMetrics
            baseline = (rowHeight - metrics.descent - metrics.ascent) / 2
        }
    var cell = 1f
        private set
    var rowHeight = 1
        private set
    private var baseline = 0f

    // The cell that [drawShape] is drawing.
    private var canvas: Canvas? = null
    private var shapeLeft = 0
    private var shapeTop = 0
    private var shapeWidth = 0

    /** Draws the fetched rows. The first one starts at [top]. */
    fun drawRows(canvas: Canvas, screen: TerminalScreen, left: Float, top: Float) {
        val data = screen.cells
        var at = 0
        var y = top
        while (at + TerminalScreen.ROW <= data.size) {
            val from = data[at]
            val to = data[at + 1]
            val runs = at + TerminalScreen.ROW
            val end = runs + data[at + 2] * TerminalScreen.RUN
            for (run in runs until end step TerminalScreen.RUN) {
                val background = data[run + 5]
                if (background != 0) fillCells(canvas, background, data[run], data[run] + data[run + 1], left, y)
            }
            if (from >= 0) fillCells(canvas, selection, from, to, left, y)
            for (run in runs until end step TerminalScreen.RUN) drawRun(canvas, screen.text, data, run, left, y)
            at = end
            y += rowHeight
        }
    }

    private fun fillCells(canvas: Canvas, color: Int, from: Int, to: Int, left: Float, y: Float) {
        fill.color = color
        canvas.drawRect(edge(left, from).toFloat(), y, edge(left, to).toFloat(), y + rowHeight, fill)
    }

    /** Whole pixels, so that neighbors meet without a gap. */
    private fun edge(left: Float, column: Int) = (left + column * cell).roundToInt()

    private fun drawRun(canvas: Canvas, text: String, data: IntArray, run: Int, left: Float, y: Float) {
        val column = data[run]
        val start = data[run + 2]
        val length = data[run + 3]
        val style = data[run + 6]
        val x = left + column * cell
        if (style and SHAPES != 0) {
            drawShapes(canvas, text, start, length, column, data[run + 4], left, y)
        } else if (length > 0) {
            paint.color = data[run + 4]
            paint.isFakeBoldText = style and BOLD != 0
            paint.textSkewX = if (style and ITALIC != 0) -0.2f else 0f
            paint.textScaleX = 1f
            var shift = 0f
            if (style and SINGLE != 0) {
                val room = data[run + 1] * cell
                val width = paint.measureText(text, start, start + length)
                if (width > room) paint.textScaleX = room / width else shift = (room - width) / 2
            }
            canvas.drawText(text, start, start + length, x + shift, y + baseline, paint)
        }
        if (style and (ANY_UNDERLINE or STRIKE) != 0) {
            drawLines(canvas, style, data[run + 4], x, x + data[run + 1] * cell, y)
        }
    }

    private fun drawLines(canvas: Canvas, style: Int, color: Int, from: Float, to: Float, y: Float) {
        val thickness = maxOf(1f, density)
        fill.color = color
        if (style and STRIKE != 0) {
            val middle = y + rowHeight * 0.55f
            canvas.drawRect(from, middle, to, middle + thickness, fill)
        }
        if (style and ANY_UNDERLINE == 0) return
        val line = minOf(y + baseline + 2 * thickness, y + rowHeight - thickness)
        when {
            style and DOTTED_UNDERLINE != 0 -> {
                var x = from
                while (x < to) {
                    canvas.drawRect(x, line, minOf(x + thickness, to), line + thickness, fill)
                    x += 3 * thickness
                }
            }
            style and CURLY_UNDERLINE != 0 -> {
                stroke.color = color
                stroke.strokeWidth = thickness
                var x = from
                var isUp = true
                while (x < to) {
                    val next = minOf(x + 2 * thickness, to)
                    val low = line + thickness
                    val high = line - thickness
                    canvas.drawLine(x, if (isUp) low else high, next, if (isUp) high else low, stroke)
                    x = next
                    isUp = !isUp
                }
            }
            else -> {
                canvas.drawRect(from, line, to, line + thickness, fill)
                if (style and DOUBLE_UNDERLINE != 0) {
                    canvas.drawRect(from, line - 2 * thickness, to, line - thickness, fill)
                }
            }
        }
    }

    private fun drawShapes(
        canvas: Canvas,
        text: String,
        start: Int,
        length: Int,
        column: Int,
        color: Int,
        left: Float,
        y: Float,
    ) {
        this.canvas = canvas
        fill.color = color
        smooth.color = color
        stroke.color = color
        shapeTop = y.roundToInt()
        for (index in 0 until length) {
            shapeLeft = edge(left, column + index)
            shapeWidth = edge(left, column + index + 1) - shapeLeft
            stroke.strokeWidth = lightLine(shapeWidth).toFloat()
            drawShape(text[start + index], shapeWidth, rowHeight, this)
        }
        this.canvas = null
    }

    override fun rect(left: Int, top: Int, right: Int, bottom: Int) {
        canvas?.drawRect(
            (shapeLeft + left).toFloat(),
            (shapeTop + top).toFloat(),
            (shapeLeft + right).toFloat(),
            (shapeTop + bottom).toFloat(),
            fill,
        )
    }

    override fun shade(alpha: Int) {
        val color = fill.color
        fill.alpha = alpha * fill.alpha / 255
        rect(0, 0, shapeWidth, rowHeight)
        fill.color = color
    }

    override fun line(fromX: Int, fromY: Int, toX: Int, toY: Int) {
        canvas?.drawLine(
            (shapeLeft + fromX).toFloat(),
            (shapeTop + fromY).toFloat(),
            (shapeLeft + toX).toFloat(),
            (shapeTop + toY).toFloat(),
            stroke,
        )
    }

    override fun corner(toRight: Boolean, toBottom: Boolean) {
        val light = lightLine(shapeWidth)
        // The middle of the straight lines that it connects.
        val x = shapeLeft + (shapeWidth - light) / 2 + light / 2f
        val y = shapeTop + (rowHeight - light) / 2 + light / 2f
        val endX = (shapeLeft + if (toRight) shapeWidth else 0).toFloat()
        val endY = (shapeTop + if (toBottom) rowHeight else 0).toFloat()
        val radius = shapeWidth / 2f
        path.rewind()
        path.moveTo(x, endY)
        path.lineTo(x, y + if (toBottom) radius else -radius)
        path.quadTo(x, y, endX, y)
        canvas?.drawPath(path, stroke)
    }

    override fun triangle(x0: Int, y0: Int, x1: Int, y1: Int, x2: Int, y2: Int) {
        path.rewind()
        path.moveTo((shapeLeft + x0).toFloat(), (shapeTop + y0).toFloat())
        path.lineTo((shapeLeft + x1).toFloat(), (shapeTop + y1).toFloat())
        path.lineTo((shapeLeft + x2).toFloat(), (shapeTop + y2).toFloat())
        path.close()
        canvas?.drawPath(path, smooth)
    }

    /** Draws every cursor except a block in a focused view, which is part of the rows. */
    fun drawCursor(canvas: Canvas, screen: TerminalScreen, left: Float, top: Float, isFocused: Boolean) {
        val x = left + screen.cursorColumn * cell
        val y = top + screen.cursorRow * rowHeight
        val right = x + screen.cursorWidth * cell
        val thickness = 2 * density
        fill.color = cursor
        if (!isFocused) {
            stroke.color = cursor
            stroke.strokeWidth = density
            val half = density / 2
            canvas.drawRect(x + half, y + half, right - half, y + rowHeight - half, stroke)
            return
        }
        when (screen.cursorShape) {
            CursorShape.Bar -> canvas.drawRect(x, y, x + thickness, y + rowHeight, fill)
            CursorShape.Underline -> canvas.drawRect(x, y + rowHeight - thickness, right, y + rowHeight, fill)
            CursorShape.Block, CursorShape.Hidden -> Unit
        }
    }

    /** A drop whose tip is at [x], [y], hanging to the left at the start of a selection. */
    fun drawHandle(canvas: Canvas, x: Float, y: Float, isStart: Boolean) {
        canvas.save()
        canvas.translate(x, y)
        if (isStart) canvas.scale(-1f, 1f)
        smooth.color = handle
        canvas.drawCircle(handleRadius, handleRadius, handleRadius, smooth)
        canvas.drawRect(0f, 0f, handleRadius, handleRadius, smooth)
        canvas.restore()
    }

    fun drawScrollbar(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float) {
        fill.color = scrollbar
        canvas.drawRect(left, top, right, bottom, fill)
    }
}
