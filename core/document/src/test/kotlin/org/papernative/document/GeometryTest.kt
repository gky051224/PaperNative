package org.papernative.document

import org.junit.Assert.*
import org.junit.Test
import org.papernative.model.*
import kotlin.math.abs

class GeometryTest {
    private fun point(x: Float, y: Float, time: Long = 0) = InkPoint(x, y, 1f, time)
    private fun line(
        id: String = "line", x1: Float = 0f, y1: Float = 100f,
        x2: Float = 100f, y2: Float = 100f, group: String = id, segment: Int = 0,
    ) = Stroke(id, Tool.PEN, 0xff123456.toInt(), 2f,
        listOf(point(x1, y1), point(x2, y2, 100)), 42L, group, segment)
    private fun rectangle(left: Float, top: Float, right: Float, bottom: Float) =
        listOf(left to top, right to top, right to bottom, left to bottom)
    private fun text(id: String = "text", x: Float = 100f, y: Float = 100f) =
        PageElement(id = id, kind = ElementKind.TEXT, x = x, y = y, width = 100f,
            height = 50f, paintOrder = 17L, text = "Hello", fontSize = 20f)

    @Test fun lassoSelectsAllStorageSegmentsInTouchedLogicalStroke() {
        val first=line("first",100f,100f,200f,100f,"shared",0)
        val second=line("second",700f,700f,800f,700f,"shared",1)
        val unrelated=line("other",900f,900f,950f,900f)
        val selected=SelectionGeometry.select(listOf(first,second,unrelated),emptyList(),rectangle(90f,90f,210f,110f))
        assertEquals(listOf(first,second),selected.strokes)
    }

    @Test fun sparseSegmentIsSplitAtAnalyticalCircleBoundaries() {
        val original = line()
        val edit = PartialEraser.erase(listOf(original), listOf(50f to 100f), 9f)
        assertEquals(listOf(original), edit.removed)
        assertEquals(2, edit.added.size)
        assertEquals(40f, edit.added[0].points.last().x, 0.0001f)
        assertEquals(60f, edit.added[1].points.first().x, 0.0001f)
        assertEquals(original.id, edit.added.first().id)
        assertEquals(listOf(0, 1), edit.added.map { it.segmentIndex })
        assertTrue(edit.added.all { it.groupId == original.groupId && it.paintOrder == original.paintOrder })
        assertEquals(2, edit.added.map { it.id }.distinct().size)
    }

    @Test fun interpolatesPressureTimeTiltAndOrientation() {
        val original = line().copy(points = listOf(
            InkPoint(0f, 100f, 0.2f, 100, 0f, 10f),
            InkPoint(100f, 100f, 0.8f, 1100, 50f, 60f)))
        val edit = PartialEraser.erase(listOf(original), listOf(50f to 100f), 9f)
        val boundary = edit.added.first().points.last()
        assertEquals(0.44f, boundary.pressure, 0.0001f)
        assertEquals(500L, boundary.timeMillis)
        assertEquals(20f, boundary.tilt, 0.0001f)
        assertEquals(30f, boundary.orientation, 0.0001f)
    }

    @Test fun timestampInterpolationNearLongMaximumIsMonotonic() {
        val original = line().copy(points = listOf(point(0f, 100f, Long.MAX_VALUE - 100),
            point(100f, 100f, Long.MAX_VALUE)))
        val edit = PartialEraser.erase(listOf(original), listOf(50f to 100f), 9f)
        assertEquals(Long.MAX_VALUE - 60, edit.added[0].points.last().timeMillis)
        assertEquals(Long.MAX_VALUE - 40, edit.added[1].points.first().timeMillis)
    }

    @Test fun continuousSweepCrossesStrokeEvenWhenBothEraserSamplesAreOutsidePage() {
        val edit = PartialEraser.erase(listOf(line()), listOf(50f to -500f, 50f to 2000f), 9f)
        assertEquals(2, edit.added.size)
        assertEquals(40f, edit.added[0].points.last().x, 0.0001f)
        assertEquals(60f, edit.added[1].points.first().x, 0.0001f)
    }

    @Test fun diagonalCapsuleUsesPerpendicularNotAxisAlignedWidth() {
        val edit = PartialEraser.erase(listOf(line()), listOf(0f to 50f, 100f to 150f), 9f)
        assertEquals(2, edit.added.size)
        assertEquals((50.0 - 10.0 * kotlin.math.sqrt(2.0)).toFloat(),
            edit.added[0].points.last().x, 0.0001f)
    }

    @Test fun eraserEndpointCapIsRound() {
        val edit = PartialEraser.erase(listOf(line()), listOf(50f to 90f, 50f to 94f), 9f)
        assertEquals(42f, edit.added[0].points.last().x, 0.0001f)
        assertEquals(58f, edit.added[1].points.first().x, 0.0001f)
    }

    @Test fun multipleOverlappingCapsulesMergeAndDoNotLeaveInternalFragments() {
        val edit = PartialEraser.erase(listOf(line()),
            listOf(40f to 90f, 40f to 110f, 45f to 110f, 45f to 90f), 9f)
        assertEquals(2, edit.added.size)
        assertEquals(30f, edit.added[0].points.last().x, 0.0001f)
        assertEquals(55f, edit.added[1].points.first().x, 0.0001f)
    }

    @Test fun disjointCutsLeaveThreeFragments() {
        val edit = PartialEraser.erase(listOf(line()),
            listOf(25f to 100f, 25f to 0f, 75f to 0f, 75f to 100f), 4f)
        assertEquals(3, edit.added.size)
        assertEquals(listOf(0, 1, 2), edit.added.map { it.segmentIndex })
        assertEquals(30f, edit.added[1].points.first().x, 0.0001f)
        assertEquals(70f, edit.added[1].points.last().x, 0.0001f)
    }

    @Test fun dotAndRepeatedSamplesHandleDegenerateSegments() {
        val dot = line().copy(points = listOf(point(50f, 100f)))
        val removed = PartialEraser.erase(listOf(dot), listOf(50f to 100f, 50f to 100f), 0f)
        assertEquals(listOf(dot), removed.removed)
        assertTrue(removed.added.isEmpty())
        val repeated = dot.copy(points = listOf(point(50f, 100f), point(50f, 100f, 1)))
        assertEquals(listOf(repeated), PartialEraser.erase(listOf(repeated), listOf(50f to 100f), 1f).removed)
        assertTrue(PartialEraser.erase(listOf(dot), listOf(60f to 100f), 1f).removed.isEmpty())
    }

    @Test fun totalErasureAddsNothingAndNoHitLeavesOriginalUntouched() {
        val original = line()
        val erased = PartialEraser.erase(listOf(original), listOf(0f to 100f, 100f to 100f), 1f)
        assertEquals(listOf(original), erased.removed)
        assertTrue(erased.added.isEmpty())
        assertTrue(PartialEraser.erase(listOf(original), listOf(50f to 200f), 1f).removed.isEmpty())
        assertTrue(PartialEraser.erase(listOf(original), emptyList(), 1f).removed.isEmpty())
    }

    @Test fun survivingUncutVerticesAndTheirRawSamplesArePreserved() {
        val original = line().copy(points = listOf(point(0f, 100f), point(20f, 100f, 20),
            point(80f, 100f, 80), point(100f, 100f, 100)))
        val edit = PartialEraser.erase(listOf(original), listOf(50f to 100f), 9f)
        assertEquals(original.points.take(2), edit.added[0].points.take(2))
        assertEquals(original.points.takeLast(2), edit.added[1].points.takeLast(2))
    }

    @Test fun wholeStrokeErasingRemovesOnlyTheHitGroup() {
        val a = line("a", group = "group")
        val sibling = line("sibling", y1 = 400f, y2 = 400f, group = "group", segment = 1)
        val other = line("other", y1 = 500f, y2 = 500f)
        val edit = PartialEraser.erase(listOf(a, sibling, other), listOf(50f to 100f), 9f, true)
        assertEquals(listOf(a, sibling), edit.removed)
        assertTrue(edit.added.isEmpty())
    }

    @Test fun splittingEarlierFragmentShiftsFollowingSiblingWithoutChangingPaintOrder() {
        val a = line("a", group = "g", segment = 3)
        val b = line("b", y1 = 400f, y2 = 400f, group = "g", segment = 4)
        val edit = PartialEraser.erase(listOf(b, a), listOf(50f to 100f), 9f)
        assertEquals(listOf(b, a), edit.removed)
        assertEquals(5, edit.added.single { it.id == "b" }.segmentIndex)
        assertEquals(listOf(3, 4), edit.added.filter { it.id != "b" }.map { it.segmentIndex })
        assertTrue(edit.added.all { it.paintOrder == 42L })
    }

    @Test fun eraserUndoRestoresOriginalGeometry() {
        val original = line()
        val edit = PartialEraser.erase(listOf(original), listOf(50f to 100f), 9f)
        assertEquals(listOf(original), edit.inverse().applyTo(edit.applyTo(listOf(original))))
    }

    @Test fun lassoFindsSparseCrossingLinesAndInkWidth() {
        val crossing = line()
        val edge = line("edge", y1 = 111f, y2 = 111f)
        val far = line("far", y1 = 200f, y2 = 200f)
        val selection = SelectionGeometry.select(listOf(crossing, edge, far), emptyList(),
            rectangle(40f, 90f, 60f, 110f))
        assertEquals(listOf(crossing, edge), selection.strokes)
    }

    @Test fun lassoSelectsDotsTouchingBoundaryAndHandlesClosedPolygon() {
        val dot = line().copy(points = listOf(point(40f, 100f)))
        val polygon = rectangle(40f, 90f, 60f, 110f)
        assertEquals(listOf(dot), SelectionGeometry.select(listOf(dot), emptyList(), polygon + polygon.first()).strokes)
        assertTrue(SelectionGeometry.select(listOf(dot), emptyList(), listOf(1f to 1f)).strokes.isEmpty())
    }

    @Test fun lassoFindsElementContainmentAndEdgeCrossings() {
        val image = text("image").copy(kind = ElementKind.IMAGE, assetId = "asset")
        val far = text("far", 800f, 800f)
        assertEquals(listOf(image), SelectionGeometry.select(emptyList(), listOf(image, far),
            rectangle(110f, 110f, 120f, 120f)).elements)
        assertEquals(listOf(image), SelectionGeometry.select(emptyList(), listOf(image),
            rectangle(50f, 120f, 250f, 130f)).elements)
        assertEquals(listOf(image), SelectionGeometry.select(emptyList(), listOf(image),
            rectangle(50f, 50f, 250f, 200f)).elements)
    }

    @Test fun concaveLassoDoesNotSelectBoundingBoxFalsePositive() {
        val dot = line().copy(points = listOf(point(80f, 80f)))
        val polygon = listOf(0f to 0f, 100f to 0f, 100f to 20f, 20f to 20f, 20f to 100f, 0f to 100f)
        assertTrue(SelectionGeometry.select(listOf(dot), emptyList(), polygon).strokes.isEmpty())
    }

    @Test fun boundsIncludeStrokeThicknessAndElementExtents() {
        val box = SelectionGeometry.bounds(Selection(listOf(line()), listOf(text())))
        assertEquals(-1f, box.left, 0f)
        assertEquals(99f, box.top, 0f)
        assertEquals(200f, box.right, 0f)
        assertEquals(150f, box.bottom, 0f)
        assertEquals(Bounds(0f, 0f, 0f, 0f), SelectionGeometry.bounds(Selection()))
    }

    @Test fun uniformTransformUsesTopLeftAndPreservesIdentitiesAndSamples() {
        val stroke = line(x1 = 100f, y1 = 100f, x2 = 200f, y2 = 100f)
        val element = text(x = 150f, y = 120f)
        val selection = Selection(listOf(stroke), listOf(element))
        val edit = SelectionGeometry.transform(selection, 10f, 20f, 2f)
        val transformed = edit.added.single()
        assertEquals(stroke.id, transformed.id)
        assertEquals(stroke.groupId, transformed.groupId)
        assertEquals(stroke.segmentIndex, transformed.segmentIndex)
        assertEquals(stroke.paintOrder, transformed.paintOrder)
        assertEquals(4f, transformed.width, 0f)
        assertEquals(111f, transformed.points[0].x, 0f)
        assertEquals(121f, transformed.points[0].y, 0f)
        assertEquals(200f, transformed.points[1].x - transformed.points[0].x, 0f)
        assertEquals(stroke.points.map { it.timeMillis }, transformed.points.map { it.timeMillis })
        assertEquals(stroke.points.map { it.pressure }, transformed.points.map { it.pressure })
        val addedElement = edit.addedElements.single()
        assertEquals(element.id, addedElement.id)
        assertEquals(200f, addedElement.width, 0f)
        assertEquals(100f, addedElement.height, 0f)
        assertEquals(40f, addedElement.fontSize, 0f)
        assertEquals(element.text, addedElement.text)
        assertEquals(element.paintOrder, addedElement.paintOrder)
        assertEquals(listOf(stroke), edit.removed)
        assertEquals(listOf(element), edit.removedElements)
    }

    @Test fun transformClampsEntireSelectionWithoutClampingIndividualPoints() {
        val selection = Selection(listOf(line(x1 = 100f, x2 = 300f)), listOf(text(x = 400f)))
        val edit = SelectionGeometry.transform(selection, 10000f, -10000f, 2f)
        val transformed = Selection(edit.added, edit.addedElements)
        val box = SelectionGeometry.bounds(transformed)
        assertTrue(box.left >= -0.001f && box.top >= -0.001f)
        assertTrue(box.right <= PAGE_WIDTH + 0.001f && box.bottom <= PAGE_HEIGHT + 0.001f)
        assertEquals(400f, edit.added.single().points[1].x - edit.added.single().points[0].x, 0.001f)
        assertEquals(200f, edit.addedElements.single().width, 0.001f)
    }

    @Test fun transformRespectsWidthFontLimitsAndFitsHugeScale() {
        val thick = line(x1 = 100f, x2 = 200f).copy(width = 50f)
        val edit = SelectionGeometry.transform(Selection(listOf(thick)), 0f, 0f, Float.MAX_VALUE)
        assertEquals(100f, edit.added.single().width, 0f)
        val thin = line(x1 = 100f, x2 = 200f).copy(width = 0.1f)
        assertEquals(0.1f, SelectionGeometry.transform(Selection(listOf(thin)), 0f, 0f, 0.001f).added.single().width, 0f)
        val element = text().copy(fontSize = 500f)
        val fontEdit = SelectionGeometry.transform(Selection(elements = listOf(element)), 0f, 0f, 100f)
        assertEquals(500f, fontEdit.addedElements.single().fontSize, 0f)
        val tiny = SelectionGeometry.transform(Selection(elements = listOf(text())), 0f, 0f, 0.000001f)
        assertEquals(1f, tiny.addedElements.single().fontSize, 0f)
        assertTrue(tiny.addedElements.single().width > 0f)
    }

    @Test fun outsidePageInkIsMovedBackInsideIncludingItsWidth() {
        val original = line(x1 = -50f, y1 = -50f, x2 = 1050f, y2 = 1450f)
        val edit = SelectionGeometry.transform(Selection(listOf(original)), 0f, 0f, 1f)
        val box = SelectionGeometry.bounds(Selection(edit.added))
        assertTrue(box.left >= -0.001f && box.top >= -0.001f)
        assertTrue(box.right <= PAGE_WIDTH + 0.001f && box.bottom <= PAGE_HEIGHT + 0.001f)
    }

    @Test fun emptyTransformAndInvalidInputsAreWellDefined() {
        assertTrue(SelectionGeometry.transform(Selection(), 1f, 2f, 3f).added.isEmpty())
        reject { PartialEraser.erase(listOf(line()), listOf(Float.NaN to 0f), 1f) }
        reject { PartialEraser.erase(listOf(line()), emptyList(), -1f) }
        reject { SelectionGeometry.transform(Selection(), 0f, 0f, 0f) }
        reject { SelectionGeometry.transform(Selection(), Float.POSITIVE_INFINITY, 0f, 1f) }
        reject { SelectionGeometry.select(emptyList(), emptyList(), listOf(0f to Float.NaN)) }
    }

    @Test fun pdfFitPreservesAspectCentersAndContainsPortraitLandscapeAndSquare() {
        for ((w, h) in listOf(612f to 792f, 792f to 612f, 100f to 100f, 100f to 1000f)) {
            val mapping = PdfPageMapping.fit(w, h)
            assertTrue(mapping.left >= 0f && mapping.top >= 0f)
            assertTrue(mapping.left + mapping.width <= PAGE_WIDTH + 0.001f)
            assertTrue(mapping.top + mapping.height <= PAGE_HEIGHT + 0.001f)
            assertEquals(PAGE_WIDTH, mapping.left * 2f + mapping.width, 0.001f)
            assertEquals(PAGE_HEIGHT, mapping.top * 2f + mapping.height, 0.001f)
            assertEquals(w / h, mapping.width / mapping.height, 0.00001f)
            assertTrue(abs(mapping.width - PAGE_WIDTH) < 0.001f || abs(mapping.height - PAGE_HEIGHT) < 0.001f)
        }
        assertEquals(PdfPageMapping(0f, 0f, PAGE_WIDTH, PAGE_HEIGHT), PdfPageMapping.fit(1000, 1414))
    }

    @Test fun pdfFitRejectsInvalidDimensionsAndHandlesLargeFiniteInputs() {
        reject { PdfPageMapping.fit(0f, 100f) }
        reject { PdfPageMapping.fit(100f, Float.NaN) }
        reject { PdfPageMapping.fit(-1, 100) }
        assertEquals(1000f, PdfPageMapping.fit(Float.MAX_VALUE, Float.MAX_VALUE).width, 0f)
    }

    private fun reject(block: () -> Unit) {
        try { block(); fail("Expected invalid input") } catch (_: IllegalArgumentException) { }
    }
}
