package org.papernative.document

import org.papernative.model.InkPoint
import org.papernative.model.Stroke
import org.papernative.model.newId
import kotlin.math.*

/** Analytical swept-capsule erasing, in canonical page coordinates (also outside the page).
 *
 * The full nominal half-width is used at every sample, conservatively covering variable
 * pressure ink. Work depends on sample/path segments, never on distance or pixel density.
 * Fragments retain paintOrder/groupId; segmentIndex follows their original traversal order.
 */
object PartialEraser {
    fun erase(
        strokes: List<Stroke>, path: List<Pair<Float, Float>>, radius: Float,
        wholeStroke: Boolean = false,
    ): StrokeEdit {
        require(radius.isFinite() && radius >= 0f)
        require(path.all { it.first.isFinite() && it.second.isFinite() })
        if (path.isEmpty() || strokes.isEmpty()) return StrokeEdit()
        val pieces = strokes.map { stroke -> cut(stroke, path, radius.toDouble()) }
        if (wholeStroke) {
            val groups = strokes.indices.filter { pieces[it] != null }.map { strokes[it].groupId }.toSet()
            return StrokeEdit(removed = strokes.filter { it.groupId in groups })
        }
        if (pieces.all { it == null }) return StrokeEdit()

        val replacements = strokes.indices.map { index ->
            pieces[index]?.mapIndexed { fragmentIndex, points ->
                strokes[index].copy(id = if (fragmentIndex == 0) strokes[index].id else newId(), points = points)
            } ?: listOf(strokes[index])
        }.toMutableList()
        // Splitting an already fragmented group must not collide with its next segmentIndex.
        // Shift only following siblings that need room, and include those changes in the edit.
        val changedGroups = strokes.indices.filter { pieces[it] != null }.map { strokes[it].groupId }.toSet()
        for (group in changedGroups) {
            val indices = strokes.indices.filter { strokes[it].groupId == group }
                .sortedWith(compareBy<Int> { strokes[it].segmentIndex }.thenBy { it })
            var next = 0L
            for (index in indices) {
                next = max(next, strokes[index].segmentIndex.toLong())
                replacements[index] = replacements[index].map { fragment ->
                    require(next <= Int.MAX_VALUE) { "Too many stroke fragments" }
                    fragment.copy(segmentIndex = (next++).toInt())
                }
            }
        }
        val removed = mutableListOf<Stroke>()
        val added = mutableListOf<Stroke>()
        for (index in strokes.indices) {
            if (replacements[index] != listOf(strokes[index])) {
                removed += strokes[index]
                added += replacements[index]
            }
        }
        return StrokeEdit(added = added, removed = removed)
    }

    private data class Interval(val start: Double, val end: Double)

    /** Null means untouched; an empty list means completely removed. */
    private fun cut(stroke: Stroke, path: List<Pair<Float, Float>>, radius: Double): List<List<InkPoint>>? {
        val reach = radius + stroke.width / 2.0
        if (stroke.points.size == 1) {
            val point = stroke.points.single()
            return if (hits(point, point, path, reach).isEmpty()) null else emptyList()
        }
        var touched = false
        val fragments = mutableListOf<List<InkPoint>>()
        var current = mutableListOf<InkPoint>()
        fun finish() { if (current.isNotEmpty()) fragments += current; current = mutableListOf() }
        for (i in 0 until stroke.points.lastIndex) {
            val a = stroke.points[i]
            val b = stroke.points[i + 1]
            val erased = hits(a, b, path, reach)
            if (erased.isEmpty()) {
                if (current.isEmpty()) current += a
                current += b
                continue
            }
            touched = true
            var cursor = 0.0
            for (interval in erased) {
                if (interval.start > cursor) {
                    if (current.isEmpty()) current += interpolate(a, b, cursor)
                    current += interpolate(a, b, interval.start)
                }
                finish()
                cursor = max(cursor, interval.end)
            }
            if (cursor < 1.0) {
                current += interpolate(a, b, cursor)
                current += b
            }
        }
        finish()
        return if (touched) fragments else null
    }

    private fun interpolate(a: InkPoint, b: InkPoint, t: Double): InkPoint {
        if (t <= 0.0) return a
        if (t >= 1.0) return b
        fun mix(x: Float, y: Float) = (x.toDouble() + (y.toDouble() - x) * t).toFloat()
        // Subtract as Long first: adjacent timestamps remain precise even near Long.MAX_VALUE.
        val time = a.timeMillis + ((b.timeMillis - a.timeMillis).toDouble() * t).toLong()
            .coerceIn(0L, b.timeMillis - a.timeMillis)
        return InkPoint(mix(a.x, b.x), mix(a.y, b.y), mix(a.pressure, b.pressure), time,
            mix(a.tilt, b.tilt), mix(a.orientation, b.orientation))
    }

    private fun hits(a: InkPoint, b: InkPoint, path: List<Pair<Float, Float>>, radius: Double): List<Interval> {
        val intervals = mutableListOf<Interval>()
        val ax = a.x.toDouble(); val ay = a.y.toDouble()
        val dx = b.x.toDouble() - ax; val dy = b.y.toDouble() - ay
        fun circle(cx: Double, cy: Double) {
            val length2 = dx * dx + dy * dy
            if (length2 == 0.0) {
                if (hypot(ax - cx, ay - cy) <= radius) intervals += Interval(0.0, 1.0)
                return
            }
            val projection = ((cx - ax) * dx + (cy - ay) * dy) / length2
            val cross = (cx - ax) * dy - (cy - ay) * dx
            val distance2 = cross * cross / length2
            val remaining = radius * radius - distance2
            if (remaining < 0.0) return
            val delta = sqrt(remaining / length2)
            val start = max(0.0, projection - delta); val end = min(1.0, projection + delta)
            if (start <= end) intervals += Interval(start, end)
        }
        // Each endpoint circle is shared by adjoining capsules.
        path.forEach { circle(it.first.toDouble(), it.second.toDouble()) }
        for (i in 0 until path.lastIndex) {
            val p = path[i]; val q = path[i + 1]
            val ex = q.first.toDouble() - p.first; val ey = q.second.toDouble() - p.second
            val length = hypot(ex, ey)
            if (length == 0.0) continue
            val ux = ex / length; val uy = ey / length
            val rx = ax - p.first; val ry = ay - p.second
            var low = 0.0; var high = 1.0
            fun slab(origin: Double, direction: Double, min: Double, max: Double): Boolean {
                if (direction == 0.0) return origin >= min && origin <= max
                val first = (min - origin) / direction; val second = (max - origin) / direction
                low = kotlin.math.max(low, kotlin.math.min(first, second))
                high = kotlin.math.min(high, kotlin.math.max(first, second))
                return low <= high
            }
            if (slab(rx * ux + ry * uy, dx * ux + dy * uy, 0.0, length) &&
                slab(-rx * uy + ry * ux, -dx * uy + dy * ux, -radius, radius)) {
                intervals += Interval(low, high)
            }
        }
        if (intervals.isEmpty()) return emptyList()
        val merged = mutableListOf<Interval>()
        for (interval in intervals.sortedBy { it.start }) {
            val last = merged.lastOrNull()
            if (last != null && interval.start <= last.end) {
                merged[merged.lastIndex] = Interval(last.start, max(last.end, interval.end))
            } else merged += interval
        }
        return merged
    }
}
