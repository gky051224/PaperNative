package org.papernative.document

import org.papernative.model.*
import kotlin.math.*

data class StrokeEdit(
    val id: String = newId(), val added: List<Stroke> = emptyList(), val removed: List<Stroke> = emptyList(),
    val addedElements: List<PageElement> = emptyList(), val removedElements: List<PageElement> = emptyList(),
) {
    fun inverse() = StrokeEdit(added = removed, removed = added, addedElements = removedElements, removedElements = addedElements)
    fun applyElements(elements: List<PageElement>): List<PageElement> {
        val ids=removedElements.map {it.id}.toSet()
        val result=elements.filterNot {it.id in ids}.associateByTo(linkedMapOf()) {it.id}
        addedElements.forEach {result[it.id]=it}
        return result.values.sortedWith(compareBy<PageElement> {it.paintOrder}.thenBy {it.id})
    }
    fun applyTo(strokes: List<Stroke>): List<Stroke> {
        val ids = removed.map { it.id }.toSet()
        val result = strokes.filterNot { it.id in ids }.associateByTo(linkedMapOf()) { it.id }
        added.forEach { result[it.id] = it }
        // Stable paint order is persisted in the repository and retained on undo.
        return result.values.sortedWith(compareBy<Stroke> { it.paintOrder }.thenBy { it.groupId }.thenBy { it.segmentIndex }.thenBy { it.id })
    }
}

class EditHistory(private val limit: Int = 80) {
    private val undo = ArrayDeque<StrokeEdit>()
    private val redo = ArrayDeque<StrokeEdit>()
    val canUndo get() = undo.isNotEmpty()
    val canRedo get() = redo.isNotEmpty()
    fun record(edit: StrokeEdit) { undo.addLast(edit); redo.clear(); while (undo.size > limit) undo.removeFirst() }
    fun undo(): StrokeEdit? = if (undo.isEmpty()) null else undo.removeLast().also { redo.addLast(it) }.inverse()
    fun redo(): StrokeEdit? = if (redo.isEmpty()) null else redo.removeLast().also { undo.addLast(it) }.copy(id = newId())
    fun clear() { undo.clear(); redo.clear() }
}

class ViewportTransform {
    var scale: Float = 1f; private set
    var offsetX: Float = 0f; private set
    var offsetY: Float = 0f; private set
    private var fittedScale = 1f
    fun fit(width: Float, height: Float) {
        fittedScale = min((width - 32f) / PAGE_WIDTH, (height - 32f) / PAGE_HEIGHT).coerceAtLeast(0.01f)
        scale = fittedScale; offsetX = (width - PAGE_WIDTH * scale) / 2; offsetY = (height - PAGE_HEIGHT * scale) / 2
    }
    fun toPage(x: Float, y: Float) = ((x - offsetX) / scale) to ((y - offsetY) / scale)
    fun toScreen(x: Float, y: Float) = (x * scale + offsetX) to (y * scale + offsetY)
    fun pan(dx: Float, dy: Float) { if (dx.isFinite() && dy.isFinite()) { offsetX += dx; offsetY += dy } }
    fun zoom(factor: Float, focusX: Float, focusY: Float) {
        if (!factor.isFinite() || factor <= 0) return
        val point = toPage(focusX, focusY)
        scale = (scale * factor).coerceIn(fittedScale * 0.5f, fittedScale * 8f)
        offsetX = focusX - point.first * scale; offsetY = focusY - point.second * scale
    }
}

fun strokeTouches(stroke: Stroke, x: Float, y: Float, radius: Float): Boolean {
    val limit = radius + stroke.width / 2
    fun distance(a: InkPoint, b: InkPoint): Float {
        val dx = b.x - a.x; val dy = b.y - a.y
        val length = dx * dx + dy * dy
        val t = if (length == 0f) 0f else (((x-a.x)*dx+(y-a.y)*dy)/length).coerceIn(0f,1f)
        return hypot(x - (a.x+t*dx), y - (a.y+t*dy))
    }
    return if (stroke.points.size == 1) hypot(x-stroke.points[0].x,y-stroke.points[0].y) <= limit
    else stroke.points.zipWithNext().any { (a,b) -> distance(a,b) <= limit }
}
