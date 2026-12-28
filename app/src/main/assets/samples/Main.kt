package sample

import kotlin.math.sqrt

/** A point on the screen. */
data class Point(val x: Double, val y: Double) {
    operator fun minus(other: Point) = Point(x - other.x, y - other.y)

    val length: Double
        get() = sqrt(x * x + y * y)

    companion object {
        const val PRECISION = 0.001
        val Origin = Point(0.0, 0.0)
    }
}

sealed interface Shape {
    data class Circle(val center: Point, val radius: Double) : Shape
    data object Empty : Shape
}

suspend fun Shape.describe(): String = when (this) {
    is Shape.Circle -> "circle at ${center.x}, ${center.y}\twith radius $radius"
    Shape.Empty -> "nothing"
}

fun main() {
    val points = listOf(Point(1.0, 2.0), Point(3.0, 4.0))
    // The longest one wins.
    val longest = points.maxByOrNull { it.length } ?: return
    println("Longest: ${(longest - Point.Origin).length}")
}
