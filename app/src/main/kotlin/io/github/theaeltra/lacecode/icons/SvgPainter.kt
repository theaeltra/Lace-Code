package io.github.theaeltra.lacecode.icons

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import androidx.core.graphics.createBitmap
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Draws [svg] into a square of [size] pixels. [tint] is its `currentColor`. */
internal fun drawSvg(svg: Svg, size: Int, tint: Int): Bitmap {
    val bitmap = createBitmap(size, size)
    SvgPainter(svg, Canvas(bitmap), tint).draw(size.toFloat())
    return bitmap
}

private const val MAX_USES = 10
private const val MAX_DRAWN = 20_000

/** The properties that children take over from their parents. */
private class Look(
    val fill: String = "black",
    val fillOpacity: Float = 1f,
    val isEvenOdd: Boolean = false,
    val isClipEvenOdd: Boolean = false,
    val stroke: String = "none",
    val strokeOpacity: Float = 1f,
    val strokeWidth: Float = 1f,
    val cap: Paint.Cap = Paint.Cap.BUTT,
    val join: Paint.Join = Paint.Join.MITER,
    val miter: Float = 4f,
    val dashes: String? = null,
    val dashStart: Float = 0f,
    val color: Int,
) {
    fun of(node: SvgNode): Look {
        fun value(name: String) = node[name]?.takeUnless { it == "inherit" }
        fun number(name: String) = value(name)?.let { readNumbers(it).firstOrNull() }
        return Look(
            fill = value("fill") ?: fill,
            fillOpacity = value("fill-opacity")?.let(::share) ?: fillOpacity,
            isEvenOdd = value("fill-rule")?.let { it == "evenodd" } ?: isEvenOdd,
            isClipEvenOdd = value("clip-rule")?.let { it == "evenodd" } ?: isClipEvenOdd,
            stroke = value("stroke") ?: stroke,
            strokeOpacity = value("stroke-opacity")?.let(::share) ?: strokeOpacity,
            strokeWidth = number("stroke-width") ?: strokeWidth,
            cap = when (value("stroke-linecap")) {
                null -> cap
                "round" -> Paint.Cap.ROUND
                "square" -> Paint.Cap.SQUARE
                else -> Paint.Cap.BUTT
            },
            join = when (value("stroke-linejoin")) {
                null -> join
                "round" -> Paint.Join.ROUND
                "bevel" -> Paint.Join.BEVEL
                else -> Paint.Join.MITER
            },
            miter = number("stroke-miterlimit") ?: miter,
            dashes = value("stroke-dasharray") ?: dashes,
            dashStart = number("stroke-dashoffset") ?: dashStart,
            color = value("color")?.let(::svgColor) ?: color,
        )
    }
}

private class SvgPainter(private val svg: Svg, private val canvas: Canvas, private val tint: Int) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var drawn = 0

    fun draw(size: Float) {
        fit(svg.box, 0f, 0f, size, size)
        val look = Look(color = tint).of(svg.root)
        for (child in svg.root.children) draw(child, look, 0)
    }

    /** Puts [box] into the middle of a rectangle, as large as it fits. */
    private fun fit(box: ViewBox, x: Float, y: Float, width: Float, height: Float) {
        val scale = min(width / box.width, height / box.height)
        canvas.translate(x + (width - box.width * scale) / 2, y + (height - box.height * scale) / 2)
        canvas.scale(scale, scale)
        canvas.translate(-box.left, -box.top)
    }

    private fun draw(node: SvgNode, parent: Look, uses: Int) {
        if (++drawn > MAX_DRAWN || node["display"] == "none") return
        val opacity = node["opacity"]?.let(::share) ?: 1f
        if (opacity == 0f) return
        val isGroup = node.name in GROUPS
        val shape = if (isGroup) null else shapeOf(node) ?: return
        val look = parent.of(node)

        val saved = canvas.save()
        canvas.concat(toMatrix(matrixOf(node["transform"])))
        node["clip-path"]?.let { clip(it, shape, uses) }
        if (shape != null) {
            if (node["visibility"] != "hidden") paint(shape, look, opacity)
        } else {
            if (opacity < 1f) canvas.saveLayerAlpha(null, (opacity * 255).roundToInt())
            drawGroup(node, look, uses)
        }
        canvas.restoreToCount(saved)
    }

    private fun drawGroup(node: SvgNode, look: Look, uses: Int) {
        if (node.name == "use") {
            val target = node.target?.let(svg.ids::get) ?: return
            if (uses >= MAX_USES) return
            canvas.translate(length(node, "x"), length(node, "y"))
            if (target.name == "symbol" || target.name == "svg") {
                val width = length(node, "width", target)
                val height = length(node, "height", target)
                viewBoxOf(target)?.let { fit(it, 0f, 0f, width, height) }
                val inner = look.of(target)
                for (child in target.children) draw(child, inner, uses + 1)
            } else {
                draw(target, look, uses + 1)
            }
            return
        }
        if (node.name == "svg") {
            val x = length(node, "x")
            val y = length(node, "y")
            val box = viewBoxOf(node)
            if (box == null) canvas.translate(x, y) else fit(box, x, y, length(node, "width", node), length(node, "height", node))
        }
        for (child in node.children) draw(child, look, uses)
    }

    /** A length, where a percentage is one of the whole picture. */
    private fun length(node: SvgNode, name: String): Float =
        measure(node[name], if (name in VERTICAL) svg.box.height else svg.box.width) ?: 0f

    private fun length(node: SvgNode, name: String, fallback: SvgNode): Float {
        val whole = if (name in VERTICAL) svg.box.height else svg.box.width
        return measure(node[name], whole) ?: measure(fallback[name], whole) ?: whole
    }

    private fun shapeOf(node: SvgNode): Path? {
        fun at(name: String) = length(node, name)
        val path = Path()
        when (node.name) {
            "path" -> readPath(node["d"] ?: return null, PathBuilder(path))
            "rect" -> {
                val width = at("width")
                val height = at("height")
                if (width <= 0 || height <= 0) return null
                val rx = measure(node["rx"], svg.box.width)
                val ry = measure(node["ry"], svg.box.height)
                val box = RectF(at("x"), at("y"), at("x") + width, at("y") + height)
                val round = (rx ?: ry ?: 0f).coerceIn(0f, width / 2)
                path.addRoundRect(box, round, (ry ?: rx ?: 0f).coerceIn(0f, height / 2), Path.Direction.CW)
            }
            "circle", "ellipse" -> {
                val rx = if (node.name == "circle") at("r") else at("rx")
                val ry = if (node.name == "circle") rx else at("ry")
                if (rx <= 0 || ry <= 0) return null
                path.addOval(at("cx") - rx, at("cy") - ry, at("cx") + rx, at("cy") + ry, Path.Direction.CW)
            }
            "line" -> {
                path.moveTo(at("x1"), at("y1"))
                path.lineTo(at("x2"), at("y2"))
            }
            "polyline", "polygon" -> {
                val points = readNumbers(node["points"] ?: return null)
                if (points.size < 4) return null
                path.moveTo(points[0], points[1])
                for (index in 2 until points.size - 1 step 2) path.lineTo(points[index], points[index + 1])
                if (node.name == "polygon") path.close()
            }
            else -> return null
        }
        return path
    }

    private fun clip(value: String, shape: Path?, uses: Int) {
        val source = reference(value)?.takeIf { it.name == "clipPath" } ?: return
        val area = Path()
        for (child in source.children) addTo(area, child, Look(color = tint).of(source), uses)
        area.transform(toMatrix(matrixOf(source["transform"])))
        if (source["clipPathUnits"] == "objectBoundingBox") {
            // The size of a group is not known here, so it stays whole.
            val bounds = shape?.let(::boundsOf) ?: return
            area.transform(unitsOf(bounds))
        }
        canvas.clipPath(area)
    }

    private fun addTo(area: Path, node: SvgNode, parent: Look, uses: Int) {
        if (++drawn > MAX_DRAWN) return
        val look = parent.of(node)
        val part = if (node.name == "use") {
            val target = node.target?.let(svg.ids::get) ?: return
            if (uses >= MAX_USES) return
            Path().also {
                addTo(it, target, look, uses + 1)
                it.offset(length(node, "x"), length(node, "y"))
            }
        } else {
            val shape = shapeOf(node) ?: return
            shape.fillType = if (look.isClipEvenOdd) Path.FillType.EVEN_ODD else Path.FillType.WINDING
            shape
        }
        part.transform(toMatrix(matrixOf(node["transform"])))
        area.op(part, Path.Op.UNION)
    }

    private fun paint(shape: Path, look: Look, opacity: Float) {
        shape.fillType = if (look.isEvenOdd) Path.FillType.EVEN_ODD else Path.FillType.WINDING
        if (prepare(look.fill, look, shape, look.fillOpacity * opacity)) {
            paint.style = Paint.Style.FILL
            canvas.drawPath(shape, paint)
        }
        if (look.strokeWidth > 0 && prepare(look.stroke, look, shape, look.strokeOpacity * opacity)) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = look.strokeWidth
            paint.strokeCap = look.cap
            paint.strokeJoin = look.join
            paint.strokeMiter = look.miter
            paint.pathEffect = dashesOf(look)
            canvas.drawPath(shape, paint)
            paint.pathEffect = null
        }
    }

    private fun dashesOf(look: Look): DashPathEffect? {
        val dashes = readNumbers(look.dashes ?: return null)
        if (dashes.isEmpty() || dashes.any { it < 0 } || dashes.sum() <= 0f) return null
        val even = if (dashes.size % 2 == 0) dashes else dashes + dashes
        return DashPathEffect(even.toFloatArray(), look.dashStart)
    }

    /** Sets the color or gradient of [paint]. False when nothing is to be painted. */
    private fun prepare(value: String, look: Look, shape: Path, opacity: Float): Boolean {
        paint.shader = null
        if (value.trim().startsWith("url(")) {
            val gradient = reference(value)
            if (gradient != null) return prepareGradient(gradient, shape, look, opacity)
            return prepare(value.substringAfter(')').trim().ifEmpty { "none" }, look, shape, opacity)
        }
        val color = colorOf(value, look.color) ?: return false
        paint.color = faded(color, opacity)
        return true
    }

    private fun colorOf(value: String, current: Int) =
        if (value.trim().equals("currentColor", ignoreCase = true)) current else svgColor(value)

    private fun prepareGradient(node: SvgNode, shape: Path, look: Look, opacity: Float): Boolean {
        // A gradient takes what it does not say itself from the one it points to.
        val chain = generateSequence(node) { it.target?.let(svg.ids::get) }.take(MAX_USES).toList()
        val stops = chain.firstNotNullOfOrNull { source -> source.children.filter { it.name == "stop" }.ifEmpty { null } }
            ?: return false
        fun value(name: String) = chain.firstNotNullOfOrNull { it[name] }
        val colors = IntArray(stops.size) { index ->
            val color = colorOf(stops[index]["stop-color"] ?: "black", look.color) ?: (0xFF shl 24)
            faded(color, stops[index]["stop-opacity"]?.let(::share) ?: 1f)
        }
        var last = 0f
        val offsets = FloatArray(stops.size) { index ->
            last = maxOf(last, stops[index]["offset"]?.let(::share) ?: 0f)
            last
        }
        fun solid(): Boolean {
            paint.color = faded(colors.last(), opacity)
            return true
        }
        if (stops.size == 1) return solid()

        val isInUserSpace = value("gradientUnits") == "userSpaceOnUse"
        val width = if (isInUserSpace) svg.box.width else 1f
        val height = if (isInUserSpace) svg.box.height else 1f
        fun at(name: String, whole: Float, usual: Float) = measure(value(name), whole) ?: (usual * whole)
        val tile = when (value("spreadMethod")) {
            "reflect" -> Shader.TileMode.MIRROR
            "repeat" -> Shader.TileMode.REPEAT
            else -> Shader.TileMode.CLAMP
        }
        val shader = if (node.name == "radialGradient") {
            val whole = sqrt((width * width + height * height) / 2)
            val radius = at("r", whole, 0.5f)
            if (radius <= 0) return solid()
            RadialGradient(at("cx", width, 0.5f), at("cy", height, 0.5f), radius, colors, offsets, tile)
        } else {
            val x1 = at("x1", width, 0f)
            val y1 = at("y1", height, 0f)
            val x2 = at("x2", width, 1f)
            val y2 = at("y2", height, 0f)
            if (x1 == x2 && y1 == y2) return solid()
            LinearGradient(x1, y1, x2, y2, colors, offsets, tile)
        }
        val place = toMatrix(matrixOf(value("gradientTransform")))
        if (!isInUserSpace) {
            val bounds = boundsOf(shape)
            if (bounds.width() <= 0 || bounds.height() <= 0) return solid()
            place.postConcat(unitsOf(bounds))
        }
        shader.setLocalMatrix(place)
        paint.shader = shader
        paint.color = faded(0xFF shl 24, opacity)
        return true
    }

    private fun reference(value: String): SvgNode? {
        val name = value.substringAfter("url(", "").substringBefore(')').trim(' ', '"', '\'')
        return if (name.startsWith("#")) svg.ids[name.drop(1)] else null
    }
}

private val GROUPS = setOf("g", "svg", "use", "a", "switch")
private val VERTICAL = setOf("y", "y1", "y2", "cy", "ry", "height")

private fun measure(text: String?, whole: Float): Float? {
    val number = readNumbers(text ?: return null).firstOrNull() ?: return null
    return if (text.trimEnd().endsWith('%')) number / 100 * whole else number
}

private fun faded(color: Int, opacity: Float): Int =
    (color and 0xFFFFFF) or (((color ushr 24) * opacity).roundToInt() shl 24)

@Suppress("DEPRECATION")
private fun boundsOf(shape: Path) = RectF().also { shape.computeBounds(it, true) }

private fun unitsOf(bounds: RectF) = Matrix().apply {
    setScale(bounds.width(), bounds.height())
    postTranslate(bounds.left, bounds.top)
}

private fun toMatrix(values: FloatArray) = Matrix().apply {
    setValues(floatArrayOf(values[0], values[2], values[4], values[1], values[3], values[5], 0f, 0f, 1f))
}

private class PathBuilder(private val path: Path) : PathSink {
    override fun move(x: Float, y: Float) = path.moveTo(x, y)

    override fun line(x: Float, y: Float) = path.lineTo(x, y)

    override fun cubic(x1: Float, y1: Float, x2: Float, y2: Float, x: Float, y: Float) =
        path.cubicTo(x1, y1, x2, y2, x, y)

    override fun close() = path.close()
}
