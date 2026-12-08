package org.papernative.document

import org.junit.Assert.*
import org.junit.Test
import org.papernative.model.PAGE_HEIGHT
import org.papernative.model.PAGE_WIDTH
import kotlin.math.min

class DocumentViewportTest {
    @Test fun firstLayoutFitsWidthWithScreenGuttersAndCanonicalGap() {
        val viewport = viewport(2, 1032f, 1600f)
        assertEquals(1f, viewport.fittedScale, EPSILON)
        assertEquals(1f, viewport.scale, EPSILON)
        assertEquals(16f, viewport.offsetX, EPSILON)
        assertEquals(16f, viewport.offsetY, EPSILON)
        assertEquals(24f, viewport.pageGap, 0f)
        assertEquals(PAGE_HEIGHT + 24f, viewport.pageTop(1), 0f)
        assertEquals(PAGE_HEIGHT * 2f + 24f, viewport.documentHeight, 0f)
        assertEquals(0..1, viewport.visiblePages())
        assertEquals(0, viewport.activePage())
    }

    @Test fun transformsRoundTripAcrossPagesAndDocumentCoordinates() {
        val viewport = viewport(3)
        viewport.zoom(2f, 516f, 400f)
        viewport.scrollToPage(1)
        viewport.pan(-120f, -80f)
        for (page in 0..2) {
            val screen = viewport.toScreen(page, 140f, 275f)
            val local = viewport.toPage(page, screen.first, screen.second)
            assertPoint(140f to 275f, local)
            val document = viewport.toDocument(screen.first, screen.second)
            assertPoint(140f to (viewport.pageTop(page) + 275f), document)
        }
    }

    @Test fun hitsRejectGapsPaperEdgesGuttersAndOutsideViewport() {
        val viewport = viewport(2, 1032f, 1600f)
        assertEquals(0, viewport.hitPage(16f, 16f))
        assertEquals(0, viewport.hitPage(1015f, 1429f))
        assertNull(viewport.hitPage(1016f, 100f))
        assertNull(viewport.hitPage(15f, 100f))
        assertNull(viewport.hitPage(100f, 15f))
        assertNull(viewport.hitPage(100f, 1430f))
        assertNull(viewport.hitPage(100f, 1453f))
        assertEquals(1, viewport.hitPage(100f, 1454f))
        assertNull(viewport.hitPage(-1f, 100f))
        assertNull(viewport.hitPage(1032f, 100f))
        assertNull(viewport.hitPage(100f, 1600f))
        viewport.pan(0f, -10000f)
        val bottom = viewport.toScreen(1, 100f, PAGE_HEIGHT)
        assertNull(viewport.hitPage(bottom.first, bottom.second))
    }

    @Test fun gapOnlyAndEdgeTouchingViewportsHaveNoVisiblePages() {
        val viewport = viewport(2, 1032f, 10f)
        viewport.pan(0f, -1436f)
        assertTrue(viewport.visiblePages().isEmpty())
        assertNull(viewport.activePage())
        assertNull(viewport.hitPage(100f, 5f))
        viewport.pan(0f, 6f) // First page bottom touches y=0, but has no visible area.
        assertTrue(viewport.visiblePages().isEmpty())
        viewport.pan(0f, 1f)
        assertEquals(0..0, viewport.visiblePages())
        viewport.pan(0f, -15f) // Next page top touches y=height.
        assertTrue(viewport.visiblePages().isEmpty())
        viewport.pan(0f, -1f)
        assertEquals(1..1, viewport.visiblePages())
    }

    @Test fun scrollToPageAlignsTopAndClampsNavigationIndices() {
        val viewport = viewport(4)
        viewport.scrollToPage(2)
        assertEquals(16f, viewport.toScreen(2, 0f, 0f).second, EPSILON)
        assertEquals(2..2, viewport.visiblePages())
        assertEquals(2, viewport.activePage())
        viewport.scrollToPage(Int.MIN_VALUE)
        assertEquals(16f, viewport.offsetY, EPSILON)
        viewport.scrollToPage(Int.MAX_VALUE)
        assertEquals(16f, viewport.toScreen(3, 0f, 0f).second, EPSILON)
    }

    @Test fun pinchPreservesFocusAndPanUsesScreenPixelsAwayFromBounds() {
        val viewport = viewport(10)
        viewport.scrollToPage(4)
        val focus = viewport.toDocument(516f, 400f)
        viewport.zoom(2f, 516f, 400f)
        assertPoint(focus, viewport.toDocument(516f, 400f))
        val x = viewport.offsetX
        val y = viewport.offsetY
        viewport.pan(30f, -70f)
        assertEquals(x + 30f, viewport.offsetX, EPSILON)
        assertEquals(y - 70f, viewport.offsetY, EPSILON)
    }

    @Test fun zoomClampsToFitRelativeBoundsAndKeepsFocusWhenBoundsAllow() {
        val viewport = viewport(20)
        viewport.scrollToPage(8)
        val focus = viewport.toDocument(516f, 400f)
        viewport.zoom(Float.MAX_VALUE, 516f, 400f)
        assertEquals(viewport.fittedScale * 8f, viewport.scale, EPSILON)
        assertPoint(focus, viewport.toDocument(516f, 400f))
        val atMaximum = snapshot(viewport)
        viewport.zoom(2f, 100f, 100f)
        assertEquals(atMaximum, snapshot(viewport))
        viewport.zoom(Float.MIN_VALUE, 516f, 400f)
        assertEquals(viewport.fittedScale * 0.5f, viewport.scale, EPSILON)
        assertEquals((viewport.width - PAGE_WIDTH * viewport.scale) / 2f, viewport.offsetX, EPSILON)
        assertBounds(viewport)
    }

    @Test fun repeatedSameSizeResizeIsExactNoOpAfterPanZoomOrFit() {
        val viewport = viewport(10)
        viewport.scrollToPage(4)
        viewport.zoom(2f, 516f, 400f)
        viewport.pan(-123f, -321f)
        val before = snapshot(viewport)
        repeat(5) { viewport.resize(viewport.width, viewport.height) }
        assertEquals(before, snapshot(viewport))
        viewport.fitPage(4)
        val fitted = snapshot(viewport)
        viewport.resize(viewport.width, viewport.height)
        assertEquals(fitted, snapshot(viewport))
    }

    @Test fun genuineResizePreservesCenterDocumentPointAndRelativeZoom() {
        val viewport = viewport(20)
        viewport.zoom(2f, 516f, 400f)
        viewport.scrollToPage(8)
        viewport.pan(-150f, -250f)
        val anchor = viewport.toDocument(viewport.width / 2f, viewport.height / 2f)
        val relativeZoom = viewport.scale / viewport.fittedScale
        viewport.resize(1232f, 1000f)
        assertEquals(1232f, viewport.width, 0f)
        assertEquals(1000f, viewport.height, 0f)
        assertEquals(relativeZoom, viewport.scale / viewport.fittedScale, EPSILON)
        assertPoint(anchor, viewport.toDocument(616f, 500f))
        assertBounds(viewport)
    }

    @Test fun resizePreservesBoundsWhenCenterAnchorCannotBePreserved() {
        val viewport = viewport(1)
        viewport.resize(832f, 2000f)
        assertBounds(viewport)
        assertEquals((viewport.height - viewport.documentHeight * viewport.scale) / 2f,
            viewport.offsetY, EPSILON)
    }

    @Test fun fitPageUsesBothDimensionsAndCentersInteriorPage() {
        val viewport = viewport(5, 1032f, 1000f)
        viewport.zoom(4f, 516f, 500f)
        viewport.fitPage(2)
        val expected = min((1032f - 32f) / PAGE_WIDTH, (1000f - 32f) / PAGE_HEIGHT)
        assertEquals(expected, viewport.scale, EPSILON)
        assertPoint(516f to 500f, viewport.toScreen(2, PAGE_WIDTH / 2f, PAGE_HEIGHT / 2f))
        assertEquals(16f, viewport.toScreen(2, 0f, 0f).second, EPSILON)
        assertEquals(2..2, viewport.visiblePages())
        assertEquals(2, viewport.activePage())
        assertBounds(viewport)
    }

    @Test fun fitPageObeysMinimumZoomOnWideShortViewportAndClampsIndex() {
        val viewport = viewport(5, 2032f, 400f)
        viewport.fitPage(Int.MAX_VALUE)
        assertEquals(viewport.fittedScale * 0.5f, viewport.scale, EPSILON)
        assertEquals(4, viewport.activePage())
        viewport.fitPage(Int.MIN_VALUE)
        assertEquals(0, viewport.activePage())
        assertBounds(viewport)
    }

    @Test fun shortDocumentIsCenteredAndCannotPanIntoOverscroll() {
        val viewport = viewport(1, 1032f, 2000f)
        assertEquals((2000f - PAGE_HEIGHT) / 2f, viewport.offsetY, EPSILON)
        val before = snapshot(viewport)
        viewport.pan(Float.MAX_VALUE, -Float.MAX_VALUE)
        assertEquals(before, snapshot(viewport))
        assertBounds(viewport)
    }

    @Test fun panClampsBothAxesAndKeepsOnlyOuterGutters() {
        val viewport = viewport(3)
        viewport.zoom(2f, 516f, 400f)
        viewport.pan(Float.MAX_VALUE, Float.MAX_VALUE)
        assertEquals(16f, viewport.offsetX, EPSILON)
        assertEquals(16f, viewport.offsetY, EPSILON)
        viewport.pan(-Float.MAX_VALUE, -Float.MAX_VALUE)
        assertEquals(viewport.width - 16f - PAGE_WIDTH * viewport.scale, viewport.offsetX, EPSILON)
        assertEquals(viewport.height - 16f - viewport.documentHeight * viewport.scale, viewport.offsetY, EPSILON)
        assertBounds(viewport)
        viewport.zoom(0.001f, 0f, 0f)
        assertBounds(viewport)
    }

    @Test fun pageCountChangesClampOffsetsAndEmptyDocumentIsSafe() {
        val viewport = DocumentViewport()
        assertTrue(viewport.visiblePages().isEmpty())
        assertNull(viewport.activePage())
        assertNull(viewport.hitPage(0f, 0f))
        viewport.scrollToPage(2)
        viewport.fitPage(2)
        viewport.pan(10f, 20f)
        viewport.zoom(2f, 0f, 0f)
        viewport.resize(1032f, 800f)
        viewport.setPageCount(20)
        assertEquals(16f, viewport.offsetY, EPSILON)
        viewport.scrollToPage(19)
        viewport.setPageCount(2)
        assertBounds(viewport)
        assertEquals(1, viewport.activePage())
        viewport.setPageCount(-20)
        assertEquals(0, viewport.pageCount)
        assertEquals(0f, viewport.documentHeight, 0f)
        assertTrue(viewport.visiblePages().isEmpty())
        assertNull(viewport.activePage())
        assertNull(viewport.hitPage(500f, 400f))
        val empty = snapshot(viewport)
        viewport.scrollToPage(-1)
        viewport.fitPage(-1)
        viewport.pan(10f, 20f)
        viewport.zoom(2f, 500f, 400f)
        assertEquals(empty, snapshot(viewport))
    }

    @Test(timeout = 2000) fun twoThousandPagesUseArithmeticVisibilityAndActivePage() {
        val viewport = viewport(2000)
        assertEquals(2000 * (PAGE_HEIGHT + 24f) - 24f, viewport.documentHeight, 0f)
        repeat(2000) { index ->
            viewport.scrollToPage(index)
            assertEquals(index..index, viewport.visiblePages())
            assertEquals(index, viewport.activePage())
            assertEquals(index, viewport.hitPage(516f, 400f))
        }
        viewport.resize(1032f, 4000000f)
        assertEquals(0..1999, viewport.visiblePages())
        assertEquals(1000, viewport.activePage())
    }

    @Test fun activePageSelectsLargestIntersectionWhenTwoPagesAreVisible() {
        val viewport = viewport(3, 1032f, 1600f)
        viewport.pan(0f, -900f)
        assertEquals(0..1, viewport.visiblePages())
        assertEquals(1, viewport.activePage())
    }

    @Test fun invalidInputsAreRejectedWithoutChangingStateAndZeroResizeIsIgnored() {
        val viewport = viewport(2)
        val before = snapshot(viewport)
        viewport.resize(0f, 800f)
        viewport.resize(1032f, 0f)
        assertEquals(before, snapshot(viewport))
        val invalidCalls = listOf<() -> Unit>(
            { viewport.resize(Float.NaN, 800f) },
            { viewport.resize(1032f, Float.POSITIVE_INFINITY) },
            { viewport.resize(-1f, 800f) },
            { viewport.pan(Float.NaN, 0f) },
            { viewport.pan(0f, Float.NEGATIVE_INFINITY) },
            { viewport.zoom(0f, 500f, 400f) },
            { viewport.zoom(-1f, 500f, 400f) },
            { viewport.zoom(Float.NaN, 500f, 400f) },
            { viewport.zoom(2f, Float.POSITIVE_INFINITY, 400f) },
            { viewport.toDocument(Float.NaN, 0f) },
            { viewport.toPage(0, 0f, Float.POSITIVE_INFINITY) },
            { viewport.toScreen(0, 0f, Float.NaN) },
            { viewport.hitPage(Float.NaN, 0f) },
            { viewport.pageTop(-1) },
        )
        invalidCalls.forEach { call ->
            try {
                call()
                fail("Expected invalid input to be rejected")
            } catch (_: IllegalArgumentException) {
                assertEquals(before, snapshot(viewport))
            }
        }
    }

    private fun viewport(count: Int, width: Float = 1032f, height: Float = 800f) =
        DocumentViewport().apply { setPageCount(count); resize(width, height) }

    private fun snapshot(viewport: DocumentViewport): List<Float> = listOf(
        viewport.width, viewport.height, viewport.scale, viewport.fittedScale,
        viewport.offsetX, viewport.offsetY,
    )

    private fun assertPoint(expected: Pair<Float, Float>, actual: Pair<Float, Float>) {
        assertEquals(expected.first, actual.first, 0.01f)
        assertEquals(expected.second, actual.second, 0.01f)
    }

    private fun assertBounds(viewport: DocumentViewport) {
        fun axis(offset: Float, size: Float, content: Float) {
            if (content <= (size - 32f).coerceAtLeast(0f)) {
                assertEquals((size - content) / 2f, offset, 0.01f)
            } else {
                assertTrue(offset <= 16f + 0.01f)
                assertTrue(offset >= size - 16f - content - 0.01f)
            }
        }
        axis(viewport.offsetX, viewport.width, PAGE_WIDTH * viewport.scale)
        axis(viewport.offsetY, viewport.height, viewport.documentHeight * viewport.scale)
    }

    private companion object {
        const val EPSILON = 0.001f
    }
}
