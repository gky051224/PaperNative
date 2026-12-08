package org.papernative.document

import org.papernative.model.PAGE_HEIGHT
import org.papernative.model.PAGE_WIDTH
import org.papernative.model.PageElement
import org.papernative.model.Stroke
import kotlin.math.*

data class Selection(
    val strokes: List<Stroke> = emptyList(),
    val elements: List<PageElement> = emptyList(),
)

data class Bounds(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

/** Pure canonical-page lasso selection and a single shared, page-constrained transform. */
object SelectionGeometry {
    fun select(
        strokes: List<Stroke>, elements: List<PageElement>, polygon: List<Pair<Float, Float>>,
    ): Selection {
        require(polygon.all { it.first.isFinite() && it.second.isFinite() })
        if (polygon.size < 3) return Selection()
        val outline = polygon.map { Point(it.first.toDouble(), it.second.toDouble()) }
        val edges = outline.indices.map { outline[it] to outline[(it + 1) % outline.size] }
        fun touches(a: Point, b: Point, radius: Double): Boolean =
            inside(a, outline) || inside(b, outline) || edges.any { (c, d) ->
                segmentDistanceSquared(a, b, c, d) <= radius * radius
            }
        val touched=strokes.filter { stroke ->
                val points = stroke.points.map { Point(it.x.toDouble(), it.y.toDouble()) }
                if (points.size == 1) touches(points[0], points[0], stroke.width / 2.0)
                else (0 until points.lastIndex).any { touches(points[it], points[it + 1], stroke.width / 2.0) }
            }.map {it.groupId}.toSet()
        return Selection(
            strokes.filter {it.groupId in touched},
            elements.filter { element ->
                val left = element.x.toDouble(); val top = element.y.toDouble()
                val right = left + element.width; val bottom = top + element.height
                val corners = listOf(Point(left, top), Point(right, top), Point(right, bottom), Point(left, bottom))
                // Includes a lasso wholly inside a large image/text box, not only edge hits.
                outline.any { it.x in left..right && it.y in top..bottom } ||
                    corners.indices.any { touches(corners[it], corners[(it + 1) % corners.size], 0.0) }
            },
        )
    }

    /** Includes nominal ink extents; the empty selection has zero bounds at the origin. */
    fun bounds(selection: Selection): Bounds {
        var left = Double.POSITIVE_INFINITY; var top = Double.POSITIVE_INFINITY
        var right = Double.NEGATIVE_INFINITY; var bottom = Double.NEGATIVE_INFINITY
        fun include(l: Double, t: Double, r: Double, b: Double) {
            left = min(left, l); top = min(top, t); right = max(right, r); bottom = max(bottom, b)
        }
        for (stroke in selection.strokes) {
            val radius = stroke.width / 2.0
            stroke.points.forEach { include(it.x - radius, it.y - radius, it.x + radius, it.y + radius) }
        }
        for (element in selection.elements) {
            include(element.x.toDouble(), element.y.toDouble(), element.x.toDouble() + element.width,
                element.y.toDouble() + element.height)
        }
        if (left == Double.POSITIVE_INFINITY) return Bounds(0f, 0f, 0f, 0f)
        // Outward rounding keeps extrema conservative when raw Float samples have large magnitudes.
        fun down(value: Double): Float = value.toFloat().let { if (it.toDouble() > value) Math.nextDown(it) else it }
        fun up(value: Double): Float = value.toFloat().let { if (it.toDouble() < value) Math.nextUp(it) else it }
        return Bounds(down(left), down(top), up(right), up(bottom))
    }

    /**
     * Scale about the original top-left bounds, then translate by dx/dy. One common scale
     * and translation is clamped for the entire selection (never each point independently).
     * Stroke widths stay in .1..100; positions and element extents fit the canonical page.
     * IDs, paint order, group/segment identity and all non-geometric sample data are retained.
     */
    fun transform(selection: Selection, dx: Float, dy: Float, scale: Float): StrokeEdit {
        require(dx.isFinite() && dy.isFinite() && scale.isFinite() && scale > 0f)
        if (selection.strokes.isEmpty() && selection.elements.isEmpty()) return StrokeEdit()
        val box = bounds(selection)
        val originalWidth = box.right.toDouble() - box.left
        val originalHeight = box.bottom.toDouble() - box.top
        var minimum = 0.0
        var maximum = Double.POSITIVE_INFINITY
        if (originalWidth > 0.0) maximum = min(maximum, PAGE_WIDTH / originalWidth)
        if (originalHeight > 0.0) maximum = min(maximum, PAGE_HEIGHT / originalHeight)
        for (stroke in selection.strokes) {
            // Float model limits, rather than Double .1, avoid rejecting an existing .1f width.
            minimum = max(minimum, 0.1f.toDouble() / stroke.width)
            maximum = min(maximum, 100.0 / stroke.width)
        }
        for (element in selection.elements) {
            minimum = max(minimum, 1.0 / element.fontSize)
            maximum = min(maximum, 500.0 / element.fontSize)
            // Keep positive dimensions representable even after translating to the page edge.
            minimum = max(minimum, Math.ulp(PAGE_WIDTH).toDouble() / element.width)
            minimum = max(minimum, Math.ulp(PAGE_HEIGHT).toDouble() / element.height)
        }
        // No common scale can satisfy both constraints for a pathological oversize selection
        // with already minimum-width ink. A no-op is safer than distorting its geometry.
        if (minimum > maximum) return StrokeEdit()
        val factor = scale.toDouble().coerceIn(minimum, maximum)
        val width = originalWidth * factor
        val height = originalHeight * factor
        val left = (box.left.toDouble() + dx).coerceIn(0.0, max(0.0, PAGE_WIDTH - width))
        val top = (box.top.toDouble() + dy).coerceIn(0.0, max(0.0, PAGE_HEIGHT - height))
        fun x(value: Float) = (left + (value.toDouble() - box.left) * factor).toFloat()
        fun y(value: Float) = (top + (value.toDouble() - box.top) * factor).toFloat()
        val added = selection.strokes.map { stroke ->
            stroke.copy(width = (stroke.width * factor).toFloat().coerceIn(0.1f, 100f),
                points = stroke.points.map { it.copy(x = x(it.x), y = y(it.y)) })
        }
        val elements = selection.elements.map { element ->
            val newX = x(element.x).coerceIn(0f, PAGE_WIDTH)
            val newY = y(element.y).coerceIn(0f, PAGE_HEIGHT)
            element.copy(x = newX, y = newY,
                width = (element.width * factor).toFloat().coerceAtMost(PAGE_WIDTH - newX),
                height = (element.height * factor).toFloat().coerceAtMost(PAGE_HEIGHT - newY),
                fontSize = (element.fontSize * factor).toFloat().coerceIn(1f, 500f))
        }
        return StrokeEdit(added = added, removed = selection.strokes,
            addedElements = elements, removedElements = selection.elements)
    }

    private data class Point(val x: Double, val y: Double)
    private fun cross(a: Point, b: Point, c: Point) =
        (b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x)

    private fun onSegment(p: Point, a: Point, b: Point) = cross(a, b, p) == 0.0 &&
        p.x in min(a.x, b.x)..max(a.x, b.x) && p.y in min(a.y, b.y)..max(a.y, b.y)

    private fun inside(p: Point, polygon: List<Point>): Boolean {
        var inside = false
        for (i in polygon.indices) {
            val a = polygon[i]; val b = polygon[(i + 1) % polygon.size]
            if (onSegment(p, a, b)) return true
            if ((a.y > p.y) != (b.y > p.y) &&
                p.x < (b.x - a.x) * (p.y - a.y) / (b.y - a.y) + a.x) inside = !inside
        }
        return inside
    }

    private fun pointDistanceSquared(p: Point, a: Point, b: Point): Double {
        val dx = b.x - a.x; val dy = b.y - a.y
        val length2 = dx * dx + dy * dy
        val t = if (length2 == 0.0) 0.0 else (((p.x - a.x) * dx + (p.y - a.y) * dy) / length2).coerceIn(0.0, 1.0)
        val x = p.x - a.x - t * dx; val y = p.y - a.y - t * dy
        return x * x + y * y
    }

    private fun segmentDistanceSquared(a: Point, b: Point, c: Point, d: Point): Double {
        val ac = cross(a, b, c); val ad = cross(a, b, d)
        val ca = cross(c, d, a); val cb = cross(c, d, b)
        if (((ac > 0.0 && ad < 0.0) || (ac < 0.0 && ad > 0.0)) &&
            ((ca > 0.0 && cb < 0.0) || (ca < 0.0 && cb > 0.0))) return 0.0
        if (onSegment(a, c, d) || onSegment(b, c, d) || onSegment(c, a, b) || onSegment(d, a, b)) return 0.0
        return min(min(pointDistanceSquared(a, c, d), pointDistanceSquared(b, c, d)),
            min(pointDistanceSquared(c, a, b), pointDistanceSquared(d, a, b)))
    }
}
