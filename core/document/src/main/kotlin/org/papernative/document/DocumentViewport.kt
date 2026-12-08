package org.papernative.document

import org.papernative.model.PAGE_HEIGHT
import org.papernative.model.PAGE_WIDTH
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Pure geometry for a vertical stack of canonical pages. Offsets and pan deltas are in screen
 * pixels; page coordinates and [pageGap] are in document units. Page rectangles are half-open.
 *
 * Scrolling retains a 16-screen-pixel outer gutter. An axis smaller than the available viewport
 * is centered (including a short document vertically). Anchors are preserved unless bounds
 * require clamping. Invalid arguments (including nonfinite values) are rejected, except counts/navigation indices
 * are clamped and zero-sized resize notifications are ignored.
 */
class DocumentViewport {
    val pageGap: Float = 24f
    var width: Float = 0f
        private set
    var height: Float = 0f
        private set
    var pageCount: Int = 0
        private set
    var scale: Float = 1f
        private set
    var offsetX: Float = 0f
        private set
    var offsetY: Float = 0f
        private set
    var fittedScale: Float = 1f
        private set

    val documentHeight: Float
        get() = if (pageCount == 0) 0f else pageCount * pageStride - pageGap

    private val pageStride: Float get() = PAGE_HEIGHT + pageGap
    private val ready: Boolean get() = width > 0f && height > 0f

    /** First layout fits width; subsequent layouts retain center document point and relative zoom. */
    fun resize(width: Float, height: Float) {
        requireFinite(width, height)
        require(width >= 0f && height >= 0f)
        if (width == 0f || height == 0f || (this.width == width && this.height == height)) return
        val anchor = if (ready) toDocument(this.width / 2f, this.height / 2f) else null
        val relativeZoom = if (ready) scale / fittedScale else 1f
        this.width = width
        this.height = height
        fittedScale = ((width - GUTTER * 2f) / PAGE_WIDTH).coerceAtLeast(MIN_FITTED_SCALE)
        scale = (fittedScale.toDouble() * relativeZoom).coerceIn(minScale, maxScale).toFloat()
        offsetX = if (anchor == null) centered(width, PAGE_WIDTH.toDouble() * scale)
            else finiteFloat(width / 2.0 - anchor.first.toDouble() * scale)
        offsetY = if (anchor == null) GUTTER
            else finiteFloat(height / 2.0 - anchor.second.toDouble() * scale)
        clampOffsets()
    }

    fun setPageCount(count: Int) {
        pageCount = count.coerceAtLeast(0)
        clampOffsets()
    }

    /** Layout geometry is available for any nonnegative index, even before pages are loaded. */
    fun pageTop(index: Int): Float {
        require(index >= 0)
        return index * pageStride
    }

    fun toDocument(x: Float, y: Float): Pair<Float, Float> {
        requireFinite(x, y)
        return finiteFloat((x.toDouble() - offsetX) / scale) to
            finiteFloat((y.toDouble() - offsetY) / scale)
    }

    fun toPage(index: Int, x: Float, y: Float): Pair<Float, Float> {
        val top = pageTop(index)
        val point = toDocument(x, y)
        return point.first to finiteFloat(point.second.toDouble() - top)
    }

    fun toScreen(index: Int, x: Float, y: Float): Pair<Float, Float> {
        requireFinite(x, y)
        val top = pageTop(index)
        return finiteFloat(x.toDouble() * scale + offsetX) to
            finiteFloat((top.toDouble() + y) * scale + offsetY)
    }

    /** Returns null in gutters, gaps, outside the viewport, or when there are no pages. */
    fun hitPage(screenX: Float, screenY: Float): Int? {
        requireFinite(screenX, screenY)
        if (!ready || pageCount == 0 || screenX < 0f || screenX >= width ||
            screenY < 0f || screenY >= height) return null
        val x = (screenX.toDouble() - offsetX) / scale
        val y = (screenY.toDouble() - offsetY) / scale
        if (x < 0.0 || x >= PAGE_WIDTH || y < 0.0 || y >= documentHeight) return null
        val index = floor(y / pageStride).toInt()
        return index.takeIf { it < pageCount && y - it.toDouble() * pageStride < PAGE_HEIGHT }
    }

    /** Positive-area intersections only; constant time and allocation independent of page count. */
    fun visiblePages(): IntRange {
        if (!ready || pageCount == 0 || offsetX >= width ||
            offsetX.toDouble() + PAGE_WIDTH.toDouble() * scale <= 0.0) return IntRange.EMPTY
        val top = -offsetY.toDouble() / scale
        val bottom = (height.toDouble() - offsetY) / scale
        val first = max(0.0, floor((top - PAGE_HEIGHT) / pageStride) + 1.0)
        val last = min(pageCount - 1.0, ceil(bottom / pageStride) - 1.0)
        return if (first > last) IntRange.EMPTY else first.toInt()..last.toInt()
    }

    fun pan(dx: Float, dy: Float) {
        requireFinite(dx, dy)
        if (!ready || pageCount == 0) return
        offsetX = finiteFloat(offsetX.toDouble() + dx)
        offsetY = finiteFloat(offsetY.toDouble() + dy)
        clampOffsets()
    }

    /** Keeps the document point beneath the focus fixed, subject to document bounds. */
    fun zoom(factor: Float, focusX: Float, focusY: Float) {
        requireFinite(factor, focusX, focusY)
        require(factor > 0f)
        if (!ready || pageCount == 0) return
        val point = toDocument(focusX, focusY)
        val nextScale = (scale.toDouble() * factor).coerceIn(minScale, maxScale).toFloat()
        if (nextScale == scale) return
        scale = nextScale
        offsetX = finiteFloat(focusX.toDouble() - point.first.toDouble() * scale)
        offsetY = finiteFloat(focusY.toDouble() - point.second.toDouble() * scale)
        clampOffsets()
    }

    /** Aligns the requested page top to the gutter unless the document end prevents it. */
    fun scrollToPage(index: Int) {
        if (!ready || pageCount == 0) return
        val target = index.coerceIn(0, pageCount - 1)
        offsetY = finiteFloat(GUTTER - pageTop(target).toDouble() * scale)
        clampOffsets()
    }

    /** Centers a whole page when possible within the shared half-fit to eight-fit zoom limits. */
    fun fitPage(index: Int) {
        if (!ready || pageCount == 0) return
        val target = index.coerceIn(0, pageCount - 1)
        val heightFit = ((height - GUTTER * 2f) / PAGE_HEIGHT).coerceAtLeast(MIN_FITTED_SCALE)
        scale = min(fittedScale, heightFit).toDouble().coerceIn(minScale, maxScale).toFloat()
        offsetX = centered(width, PAGE_WIDTH.toDouble() * scale)
        offsetY = finiteFloat(height / 2.0 - (pageTop(target).toDouble() + PAGE_HEIGHT / 2.0) * scale)
        clampOffsets()
    }

    /** Maximum visible area; equal-area ties favor the page nearest the viewport center. */
    fun activePage(): Int? {
        val visible = visiblePages()
        if (visible.isEmpty()) return null
        val centerY = (height / 2.0 - offsetY) / scale
        // Equal-sized, aligned pages have overlap monotonically decreasing with center distance.
        val nearest = floor((centerY - PAGE_HEIGHT / 2.0) / pageStride + 0.5)
        return nearest.coerceIn(visible.first.toDouble(), visible.last.toDouble()).toInt()
    }

    private val minScale: Double get() = fittedScale.toDouble() * 0.5
    private val maxScale: Double get() = fittedScale.toDouble() * 8.0

    private fun clampOffsets() {
        if (!ready) return
        offsetX = clampAxis(offsetX, width, PAGE_WIDTH.toDouble() * scale)
        offsetY = clampAxis(offsetY, height, documentHeight.toDouble() * scale)
    }

    private fun clampAxis(offset: Float, viewport: Float, content: Double): Float =
        if (content <= max(0.0, viewport - GUTTER * 2.0)) centered(viewport, content)
        else finiteFloat(offset.toDouble().coerceIn(min(GUTTER.toDouble(), viewport - GUTTER - content), GUTTER.toDouble()))

    private fun centered(viewport: Float, content: Double): Float = finiteFloat((viewport - content) / 2.0)

    private fun requireFinite(vararg values: Float) {
        require(values.all { it.isFinite() }) { "Viewport arguments must be finite" }
    }

    private fun finiteFloat(value: Double): Float =
        value.coerceIn(-Float.MAX_VALUE.toDouble(), Float.MAX_VALUE.toDouble()).toFloat()

    private companion object {
        const val GUTTER = 16f
        const val MIN_FITTED_SCALE = 0.001f
    }
}
