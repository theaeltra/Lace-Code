package io.github.theaeltra.lacecode.icons

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** Receives an outline in absolute coordinates. */
internal interface PathSink {
    fun move(x: Float, y: Float)

    fun line(x: Float, y: Float)

    fun cubic(x1: Float, y1: Float, x2: Float, y2: Float, x: Float, y: Float)

    fun close()
}

/** Reads the `d` attribute of an SVG path. As browsers do, it keeps what comes before a mistake. */
internal fun readPath(data: String, sink: PathSink) = PathReader(data, sink).read()

private class PathReader(private val data: String, private val sink: PathSink) {
    private var at = 0
    private var x = 0f
    private var y = 0f
    private var startX = 0f
    private var startY = 0f

    /** The second control point of the curve before, for the smooth forms. */
    private var controlX = 0f
    private var controlY = 0f

    fun read() {
        var command = ' '
        var before = ' '
        while (true) {
            skip()
            if (at >= data.length) return
            val next = data[at]
            if (next.isLetter()) {
                command = next
                at++
            } else if (command == ' ' || command == 'Z' || command == 'z') {
                return
            }
            if (before == ' ' && command != 'M' && command != 'm') return
            if (!step(command, before.uppercaseChar())) return
            before = command
            // Further pairs after a move are lines.
            if (command == 'M') command = 'L'
            if (command == 'm') command = 'l'
        }
    }

    private fun step(command: Char, before: Char): Boolean {
        val isRelative = command.isLowerCase()
        val baseX = if (isRelative) x else 0f
        val baseY = if (isRelative) y else 0f
        when (command.uppercaseChar()) {
            'M' -> {
                val (toX, toY) = numbers(2) ?: return false
                x = baseX + toX
                y = baseY + toY
                startX = x
                startY = y
                sink.move(x, y)
            }

            'L' -> {
                val (toX, toY) = numbers(2) ?: return false
                lineTo(baseX + toX, baseY + toY)
            }

            'H' -> lineTo(baseX + (number() ?: return false), y)
            'V' -> lineTo(x, baseY + (number() ?: return false))
            'C' -> {
                val n = numbers(6) ?: return false
                curveTo(baseX + n[0], baseY + n[1], baseX + n[2], baseY + n[3], baseX + n[4], baseY + n[5])
            }

            'S' -> {
                val n = numbers(4) ?: return false
                val isSmooth = before == 'C' || before == 'S'
                val fromX = if (isSmooth) 2 * x - controlX else x
                val fromY = if (isSmooth) 2 * y - controlY else y
                curveTo(fromX, fromY, baseX + n[0], baseY + n[1], baseX + n[2], baseY + n[3])
            }

            'Q' -> {
                val n = numbers(4) ?: return false
                quadTo(baseX + n[0], baseY + n[1], baseX + n[2], baseY + n[3])
            }

            'T' -> {
                val n = numbers(2) ?: return false
                val isSmooth = before == 'Q' || before == 'T'
                val overX = if (isSmooth) 2 * x - controlX else x
                val overY = if (isSmooth) 2 * y - controlY else y
                quadTo(overX, overY, baseX + n[0], baseY + n[1])
            }

            'A' -> {
                val radii = numbers(3) ?: return false
                val isLarge = flag() ?: return false
                val isClockwise = flag() ?: return false
                val (toX, toY) = numbers(2) ?: return false
                arcTo(radii[0], radii[1], radii[2], isLarge, isClockwise, baseX + toX, baseY + toY)
            }

            'Z' -> {
                sink.close()
                x = startX
                y = startY
            }

            else -> return false
        }
        return true
    }

    private fun lineTo(toX: Float, toY: Float) {
        x = toX
        y = toY
        sink.line(x, y)
    }

    private fun curveTo(x1: Float, y1: Float, x2: Float, y2: Float, toX: Float, toY: Float) {
        sink.cubic(x1, y1, x2, y2, toX, toY)
        controlX = x2
        controlY = y2
        x = toX
        y = toY
    }

    private fun quadTo(overX: Float, overY: Float, toX: Float, toY: Float) {
        sink.cubic(
            x + (overX - x) * 2 / 3,
            y + (overY - y) * 2 / 3,
            toX + (overX - toX) * 2 / 3,
            toY + (overY - toY) * 2 / 3,
            toX,
            toY,
        )
        controlX = overX
        controlY = overY
        x = toX
        y = toY
    }

    /** From the implementation notes of the SVG specification, "Conversion from endpoint to center". */
    private fun arcTo(
        radiusX: Float,
        radiusY: Float,
        turn: Float,
        isLarge: Boolean,
        isClockwise: Boolean,
        toX: Float,
        toY: Float,
    ) {
        if (x == toX && y == toY) return
        var rx = abs(radiusX).toDouble()
        var ry = abs(radiusY).toDouble()
        if (rx == 0.0 || ry == 0.0) return lineTo(toX, toY)
        val cosTurn = cos(turn * PI / 180)
        val sinTurn = sin(turn * PI / 180)
        val halfX = (x - toX) / 2.0
        val halfY = (y - toY) / 2.0
        val px = cosTurn * halfX + sinTurn * halfY
        val py = -sinTurn * halfX + cosTurn * halfY
        val size = px * px / (rx * rx) + py * py / (ry * ry)
        if (size > 1) {
            rx *= sqrt(size)
            ry *= sqrt(size)
        }
        val under = rx * rx * py * py + ry * ry * px * px
        val root = sqrt(((rx * rx * ry * ry - under) / under).coerceAtLeast(0.0))
        val sign = if (isLarge == isClockwise) -1 else 1
        val cxTurned = sign * root * rx * py / ry
        val cyTurned = -sign * root * ry * px / rx
        val centerX = cosTurn * cxTurned - sinTurn * cyTurned + (x + toX) / 2.0
        val centerY = sinTurn * cxTurned + cosTurn * cyTurned + (y + toY) / 2.0

        val start = angle(1.0, 0.0, (px - cxTurned) / rx, (py - cyTurned) / ry)
        var sweep = angle(
            (px - cxTurned) / rx,
            (py - cyTurned) / ry,
            (-px - cxTurned) / rx,
            (-py - cyTurned) / ry,
        )
        if (!isClockwise && sweep > 0) sweep -= 2 * PI
        if (isClockwise && sweep < 0) sweep += 2 * PI

        val pieces = ceil(abs(sweep) / (PI / 2) - 1e-6).toInt().coerceAtLeast(1)
        val step = sweep / pieces
        val reach = 4.0 / 3 * tan(step / 4)
        for (piece in 0 until pieces) {
            val from = start + piece * step
            val to = from + step
            fun placeX(u: Double, v: Double) = (centerX + cosTurn * rx * u - sinTurn * ry * v).toFloat()
            fun placeY(u: Double, v: Double) = (centerY + sinTurn * rx * u + cosTurn * ry * v).toFloat()
            val u1 = cos(from) - reach * sin(from)
            val v1 = sin(from) + reach * cos(from)
            val u2 = cos(to) + reach * sin(to)
            val v2 = sin(to) - reach * cos(to)
            val isLast = piece == pieces - 1
            sink.cubic(
                placeX(u1, v1),
                placeY(u1, v1),
                placeX(u2, v2),
                placeY(u2, v2),
                if (isLast) toX else placeX(cos(to), sin(to)),
                if (isLast) toY else placeY(cos(to), sin(to)),
            )
        }
        x = toX
        y = toY
    }

    private fun angle(ux: Double, uy: Double, vx: Double, vy: Double): Double {
        val length = sqrt((ux * ux + uy * uy) * (vx * vx + vy * vy))
        if (length == 0.0) return 0.0
        val angle = acos(((ux * vx + uy * vy) / length).coerceIn(-1.0, 1.0))
        return if (ux * vy - uy * vx < 0) -angle else angle
    }

    private fun numbers(count: Int): FloatArray? {
        val numbers = FloatArray(count)
        for (index in 0 until count) numbers[index] = number() ?: return null
        return numbers
    }

    /** Flags may be written without a separator, as in `a1 1 0 011 1`. */
    private fun flag(): Boolean? {
        skip()
        val flag = data.getOrNull(at)
        if (flag != '0' && flag != '1') return null
        at++
        return flag == '1'
    }

    private fun number(): Float? {
        skip()
        val end = endOfNumber(data, at)
        if (end == at) return null
        val number = data.substring(at, end).toFloatOrNull()?.takeIf(Float::isFinite)
        at = end
        return number
    }

    private fun skip() {
        while (at < data.length && (data[at].isWhitespace() || data[at] == ',')) at++
    }
}

/** Equal to [start] when no number begins there. */
internal fun endOfNumber(text: String, start: Int): Int {
    var at = start
    if (at < text.length && (text[at] == '-' || text[at] == '+')) at++
    var digits = 0
    while (at < text.length && text[at] in '0'..'9') {
        at++
        digits++
    }
    if (at < text.length && text[at] == '.') {
        at++
        while (at < text.length && text[at] in '0'..'9') {
            at++
            digits++
        }
    }
    if (digits == 0) return start
    if (at < text.length && (text[at] == 'e' || text[at] == 'E')) {
        var power = at + 1
        if (power < text.length && (text[power] == '-' || text[power] == '+')) power++
        if (power < text.length && text[power] in '0'..'9') {
            while (power < text.length && text[power] in '0'..'9') power++
            at = power
        }
    }
    return at
}

/** The numbers in a list such as `points` or `viewBox`. */
internal fun readNumbers(text: String): List<Float> {
    val numbers = ArrayList<Float>()
    var at = 0
    while (at < text.length) {
        val end = endOfNumber(text, at)
        if (end == at) {
            at++
        } else {
            text.substring(at, end).toFloatOrNull()?.takeIf(Float::isFinite)?.let(numbers::add)
            at = end
        }
    }
    return numbers
}
