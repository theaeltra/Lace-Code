package io.github.theaeltra.lacecode.terminal

/** Takes the parts of a shape in pixels inside its cell. */
internal interface ShapeSink {
    fun rect(left: Int, top: Int, right: Int, bottom: Int)

    /** Covers the whole cell with [alpha] of 255. */
    fun shade(alpha: Int)

    fun line(fromX: Int, fromY: Int, toX: Int, toY: Int)

    /** A rounded corner between the middle of the right or left edge and the middle of the bottom or top edge. */
    fun corner(toRight: Boolean, toBottom: Boolean)

    fun triangle(x0: Int, y0: Int, x1: Int, y1: Int, x2: Int, y2: Int)
}

private const val BOX_FIRST = 0x2500
private const val BLOCK_FIRST = 0x2580

private const val HEAVY = 2
private const val DOUBLE = 3

/**
 * The arms of U+2500 to U+257F: left, up, right, down. 0 none, 1 light, 2 heavy, 3 double. 0000 marks the shapes that
 * are not made of arms.
 */
private val ARMS = (
    "1010 2020 0101 0202 0000 0000 0000 0000 0000 0000 0000 0000 0011 0021 0012 0022 " +
        "1001 2001 1002 2002 0110 0120 0210 0220 1100 2100 1200 2200 0111 0121 0211 0112 " +
        "0212 0221 0122 0222 1101 2101 1201 1102 1202 2201 2102 2202 1011 2011 1021 2021 " +
        "1012 2012 1022 2022 1110 2110 1120 2120 1210 2210 1220 2220 1111 2111 1121 2121 " +
        "1211 1112 1212 2211 1221 2112 1122 2221 2122 2212 1222 2222 0000 0000 0000 0000 " +
        "3030 0303 0031 0013 0033 3001 1003 3003 0130 0310 0330 3100 1300 3300 0131 0313 " +
        "0333 3101 1303 3303 3031 1013 3033 3130 1310 3330 3131 1313 3333 0000 0000 0000 " +
        "0000 0000 0000 0000 1000 0100 0010 0001 2000 0200 0020 0002 1020 0102 2010 0201"
    ).split(' ')

/** Filled quarters of U+2596 to U+259F: 1 top left, 2 top right, 4 bottom left, 8 bottom right. */
private val QUARTERS = intArrayOf(4, 8, 1, 13, 9, 7, 11, 2, 6, 14)

/** Thickness of a light line in a cell of this width. */
internal fun lightLine(width: Int) = maxOf(1, (width + 4) / 8)

/** Draws line, block, and Powerline characters without gaps between cells. False for other characters. */
internal fun drawShape(character: Char, width: Int, height: Int, out: ShapeSink): Boolean {
    when (character.code) {
        in BOX_FIRST until BLOCK_FIRST -> drawBox(character.code, width, height, out)
        in BLOCK_FIRST..0x259F -> drawBlock(character.code, width, height, out)
        0xE0B0 -> out.triangle(0, 0, width, height / 2, 0, height)
        0xE0B1 -> {
            out.line(0, 0, width, height / 2)
            out.line(width, height / 2, 0, height)
        }
        0xE0B2 -> out.triangle(width, 0, 0, height / 2, width, height)
        0xE0B3 -> {
            out.line(width, 0, 0, height / 2)
            out.line(0, height / 2, width, height)
        }
        else -> return false
    }
    return true
}

private fun drawBox(code: Int, width: Int, height: Int, out: ShapeSink) {
    when (code) {
        in 0x2504..0x2507 -> drawDashes(3, code, width, height, out)
        in 0x2508..0x250B -> drawDashes(4, code, width, height, out)
        in 0x254C..0x254F -> drawDashes(2, code, width, height, out)
        0x256D -> out.corner(toRight = true, toBottom = true)
        0x256E -> out.corner(toRight = false, toBottom = true)
        0x256F -> out.corner(toRight = false, toBottom = false)
        0x2570 -> out.corner(toRight = true, toBottom = false)
        0x2571 -> out.line(0, height, width, 0)
        0x2572 -> out.line(0, 0, width, height)
        0x2573 -> {
            out.line(0, height, width, 0)
            out.line(0, 0, width, height)
        }
        else -> {
            val arms = ARMS[code - BOX_FIRST].map { it - '0' }
            for (side in 0..3) drawArm(side, arms, width, height, out)
        }
    }
}

/** The four kinds in a row are light and heavy across, then light and heavy down. */
private fun drawDashes(count: Int, code: Int, width: Int, height: Int, out: ShapeSink) {
    val light = lightLine(width)
    val extra = if (code % 2 == 1) maxOf(1, light / 2) else 0
    val isDown = code % 4 >= 2
    val length = if (isDown) height else width
    val from = ((if (isDown) width else height) - light) / 2 - extra
    val to = from + light + 2 * extra
    for (index in 0 until count) {
        val start = length * index / count
        val end = maxOf(start + 1, length * (index + 1) / count - maxOf(1, length / count / 3))
        if (isDown) out.rect(from, start, to, end) else out.rect(start, from, end, to)
    }
}

/** [side]: 0 left, 1 up, 2 right, 3 down. */
private fun drawArm(side: Int, arms: List<Int>, width: Int, height: Int, out: ShapeSink) {
    val weight = arms[side]
    if (weight == 0) return
    val light = lightLine(width)
    val extra = maxOf(1, light / 2)
    val isAcross = side % 2 == 0
    val isForward = side >= 2
    val length = if (isAcross) width else height
    val middle = (length - light) / 2
    val level = ((if (isAcross) height else width) - light) / 2
    // The arms to the left and to the right of this one, as lower and higher coordinates.
    val lower = arms[if (isAcross) 1 else 0]
    val higher = arms[if (isAcross) 3 else 2]
    val opposite = arms[(side + 2) % 4]

    // [shift] moves the inner end away from the middle, toward the edge of the cell.
    fun line(shift: Int, from: Int, to: Int) {
        val start = if (isForward) middle + shift else 0
        val end = if (isForward) length else middle + light - shift
        if (isAcross) out.rect(start, from, end, to) else out.rect(from, start, to, end)
    }

    if (weight == DOUBLE) {
        fun inner(near: Int, far: Int) = if (near == DOUBLE) light else if (far == DOUBLE) -light else 0
        line(inner(lower, higher), level - light, level)
        line(inner(higher, lower), level + light, level + 2 * light)
        return
    }
    val doubles = (if (lower == DOUBLE) 1 else 0) + (if (higher == DOUBLE) 1 else 0)
    val shift = when {
        doubles == 1 -> -light
        doubles == 2 && opposite == 0 -> light
        lower == HEAVY || higher == HEAVY -> -extra
        else -> 0
    }
    val more = if (weight == HEAVY) extra else 0
    line(shift, level - more, level + light + more)
}

private fun drawBlock(code: Int, width: Int, height: Int, out: ShapeSink) {
    fun down(eighths: Int) = (height * eighths + 4) / 8
    fun across(eighths: Int) = (width * eighths + 4) / 8
    when (code) {
        0x2580 -> out.rect(0, 0, width, down(4))
        in 0x2581..0x2588 -> out.rect(0, down(0x2588 - code), width, height)
        in 0x2589..0x258F -> out.rect(0, 0, maxOf(1, across(0x2590 - code)), height)
        0x2590 -> out.rect(across(4), 0, width, height)
        in 0x2591..0x2593 -> out.shade(64 * (code - 0x2590))
        0x2594 -> out.rect(0, 0, width, maxOf(1, down(1)))
        0x2595 -> out.rect(minOf(width - 1, across(7)), 0, width, height)
        else -> {
            val quarters = QUARTERS[code - 0x2596]
            if (quarters and 1 != 0) out.rect(0, 0, across(4), down(4))
            if (quarters and 2 != 0) out.rect(across(4), 0, width, down(4))
            if (quarters and 4 != 0) out.rect(0, down(4), across(4), height)
            if (quarters and 8 != 0) out.rect(across(4), down(4), width, height)
        }
    }
}
