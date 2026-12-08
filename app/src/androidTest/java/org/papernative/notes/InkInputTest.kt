package org.papernative.notes

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.papernative.notes.ink.InkCanvasView
import org.papernative.document.StrokeEdit
import org.papernative.model.*

@RunWith(AndroidJUnit4::class)
class InkInputTest {
    @Test fun nativeCanvasCannotPaintOutsideItsOwnBounds() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view=InkCanvasView(InstrumentationRegistry.getInstrumentation().targetContext)
            view.layout(0,0,400,600)
            val bitmap=Bitmap.createBitmap(600,800,Bitmap.Config.ARGB_8888)
            val canvas=Canvas(bitmap);canvas.drawColor(Color.MAGENTA)
            canvas.save();canvas.translate(50f,50f);view.draw(canvas);canvas.restore()
            assertEquals(Color.MAGENTA,bitmap.getPixel(10,10))
            assertEquals(Color.MAGENTA,bitmap.getPixel(500,700))
            assertNotEquals(Color.MAGENTA,bitmap.getPixel(200,200));bitmap.recycle()
        }
    }
    @Test fun cancelledStylusStrokeNeverCommitsAndNextStrokeCanCommit() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view=InkCanvasView(InstrumentationRegistry.getInstrumentation().targetContext);view.layout(0,0,400,600)
            val strokes=mutableListOf<Stroke>();view.onStroke={strokes+=it}
            send(view,MotionEvent.ACTION_DOWN,200f,200f,10)
            send(view,MotionEvent.ACTION_MOVE,220f,220f,20)
            send(view,MotionEvent.ACTION_CANCEL,220f,220f,30)
            assertTrue(strokes.isEmpty())
            send(view,MotionEvent.ACTION_DOWN,200f,200f,40)
            send(view,MotionEvent.ACTION_MOVE,220f,220f,50)
            send(view,MotionEvent.ACTION_UP,240f,240f,60)
            assertEquals(1,strokes.size);assertTrue(strokes.first().points.size>=2)
        }
    }
    @Test fun acceptedStrokeRemainsPaintedAfterUpUntilDelayedSnapshotBinds() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = pageView()
            view.bind(10L, emptyList(), emptyList())
            val accepted = mutableListOf<StrokeEdit>()
            view.onSubmit = { edit -> accepted.add(edit); RenderReceipt(11L, edit) }
            sendPage(view, MotionEvent.ACTION_DOWN, 200f, 700f, 10)
            sendPage(view, MotionEvent.ACTION_MOVE, 500f, 700f, 20)
            sendPage(view, MotionEvent.ACTION_UP, 800f, 700f, 30)
            assertEquals(1, accepted.size)
            assertEquals(accepted.single().added, view.strokes)
            // Draw after UP has cleared provisional points, before delivering the held snapshot.
            val beforeBind = draw(view)
            try {
                assertEquals(Color.BLACK, beforeBind.getPixel(516, 716))
                view.bind(11L, accepted.single().added, emptyList())
                val afterBind = draw(view)
                try { assertTrue(beforeBind.sameAs(afterBind)) } finally { afterBind.recycle() }
            } finally { beforeBind.recycle() }
        }
    }

    @Test fun oldSnapshotCannotEraseReceiptInkOrReplaceNewerBoundScene() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = pageView()
            view.bind(20L, emptyList(), emptyList())
            // Use the receipt's edit, not merely the submitted edit, for the optimistic scene.
            view.inkColor = Color.RED
            view.onSubmit = { edit -> RenderReceipt(21L,
                edit.copy(added = edit.added.map { it.copy(color = Color.BLACK) })) }
            sendPage(view, MotionEvent.ACTION_DOWN, 200f, 700f, 10)
            sendPage(view, MotionEvent.ACTION_UP, 800f, 700f, 20)
            val accepted = view.strokes
            assertEquals(Color.BLACK, accepted.single().color)
            view.bind(20L, emptyList(), emptyList())
            assertEquals(accepted, view.strokes)
            assertPixel(view, 500, 700, Color.BLACK)
            val text = PageElement(kind = ElementKind.TEXT, x = 100f, y = 100f,
                width = 200f, height = 80f, text = "Newer snapshot")
            view.bind(22L, accepted, listOf(text))
            view.bind(21L, emptyList(), emptyList())
            assertEquals(accepted, view.strokes)
            assertEquals(listOf(text), view.elements)
            assertPixel(view, 500, 700, Color.BLACK)
        }
    }

    @Test fun rearEraserCutsOnlyLocalInkEvenWhenWholeStrokeToolbarIsEnabled() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = pageView()
            val original = horizontalStroke()
            view.bind(1L, listOf(original), emptyList())
            view.tool = Tool.PEN
            view.wholeStrokeEraser = true
            val submitted = mutableListOf<StrokeEdit>()
            view.onSubmit = { edit -> submitted.add(edit); RenderReceipt(2L, edit) }
            sendPage(view, MotionEvent.ACTION_DOWN, 500f, 650f, 10, MotionEvent.TOOL_TYPE_ERASER)
            sendPage(view, MotionEvent.ACTION_MOVE, 500f, 750f, 20, MotionEvent.TOOL_TYPE_ERASER)
            sendPage(view, MotionEvent.ACTION_UP, 500f, 750f, 30, MotionEvent.TOOL_TYPE_ERASER)
            val edit = submitted.single()
            assertEquals(listOf(original), edit.removed)
            assertEquals(2, edit.added.size)
            assertEquals(edit.applyTo(listOf(original)), view.strokes)
            assertTrue(view.strokes.all { it.groupId == original.groupId && it.paintOrder == original.paintOrder })
            assertEquals(Tool.PEN, view.tool)
            assertPixel(view, 300, 700, Color.BLACK)
            assertPixel(view, 500, 700, Color.rgb(255, 254, 249))
            assertPixel(view, 700, 700, Color.BLACK)
        }
    }

    @Test fun cancelledRearEraseDropsPreviewWithoutSubmittingOrChangingInk() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = pageView()
            val original = horizontalStroke()
            view.bind(1L, listOf(original), emptyList())
            val submitted = mutableListOf<StrokeEdit>()
            view.onSubmit = { edit -> submitted.add(edit); RenderReceipt(2L, edit) }
            val before = draw(view)
            try {
                sendPage(view, MotionEvent.ACTION_DOWN, 500f, 650f, 10, MotionEvent.TOOL_TYPE_ERASER)
                sendPage(view, MotionEvent.ACTION_MOVE, 500f, 750f, 20, MotionEvent.TOOL_TYPE_ERASER)
                assertPixel(view, 500, 700, Color.rgb(255, 254, 249))
                sendPage(view, MotionEvent.ACTION_CANCEL, 500f, 750f, 30, MotionEvent.TOOL_TYPE_ERASER)
                assertTrue(submitted.isEmpty())
                assertEquals(listOf(original), view.strokes)
                val after = draw(view)
                try { assertTrue(before.sameAs(after)) } finally { after.recycle() }
                // Cancellation also releases the pointer so another rear-eraser gesture can commit.
                sendPage(view, MotionEvent.ACTION_DOWN, 500f, 650f, 40, MotionEvent.TOOL_TYPE_ERASER)
                sendPage(view, MotionEvent.ACTION_UP, 500f, 750f, 50, MotionEvent.TOOL_TYPE_ERASER)
                assertEquals(1, submitted.size)
            } finally { before.recycle() }
        }
    }

    @Test fun toolbarAndRearErasersPreserveImageTextAndPdfBackground() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            for (type in listOf(MotionEvent.TOOL_TYPE_STYLUS, MotionEvent.TOOL_TYPE_ERASER)) {
                val background = Bitmap.createBitmap(100, 142, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
                val image = Bitmap.createBitmap(12, 10, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
                try {
                    val view = pageView()
                    val imageId = newId()
                    val elements = listOf(
                        PageElement(kind = ElementKind.IMAGE, x = 440f, y = 650f, width = 120f,
                            height = 100f, paintOrder = 1L, assetId = imageId),
                        PageElement(kind = ElementKind.TEXT, x = 450f, y = 800f, width = 200f,
                            height = 80f, paintOrder = 2L, text = "Retained text"))
                    view.background = background
                    view.images = mapOf(imageId to image)
                    view.bind(1L, listOf(horizontalStroke()), elements)
                    view.tool = Tool.ERASER
                    val submitted = mutableListOf<StrokeEdit>()
                    view.onSubmit = { edit -> submitted.add(edit); RenderReceipt(2L, edit) }
                    val before = draw(view)
                    try {
                        sendPage(view, MotionEvent.ACTION_DOWN, 500f, 600f, 10, type)
                        sendPage(view, MotionEvent.ACTION_MOVE, 500f, 900f, 20, type)
                        sendPage(view, MotionEvent.ACTION_UP, 500f, 900f, 30, type)
                        val edit = submitted.single()
                        assertFalse(edit.removed.isEmpty())
                        assertTrue(edit.addedElements.isEmpty())
                        assertTrue(edit.removedElements.isEmpty())
                        assertEquals(elements, view.elements)
                        assertSame(background, view.background)
                        assertSame(image, view.images[imageId])
                        assertFalse(background.isRecycled)
                        val after = draw(view)
                        try {
                            assertEquals(Color.GREEN, after.getPixel(516, 716))
                            assertEquals(Color.CYAN, after.getPixel(516, 796))
                            // The swept eraser crosses text too; compare its actual rendered pixels.
                            for (y in 816 until 896) for (x in 466 until 666) {
                                assertEquals(before.getPixel(x, y), after.getPixel(x, y))
                            }
                        } finally { after.recycle() }
                    } finally { before.recycle() }
                } finally { background.recycle(); image.recycle() }
            }
        }
    }

    @Test fun lassoMovePublishesUpdatedObjectAndNewSnapshotClearsStaleSelection() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view=pageView();view.tool=Tool.LASSO
            val text=PageElement(kind=ElementKind.TEXT,x=200f,y=300f,width=200f,height=100f,text="Move me")
            view.bind(1L,emptyList(),listOf(text))
            var selected=emptyList<PageElement>()
            view.onSelection={selected=it}
            var receipt=1L
            view.onSubmit={edit->RenderReceipt(++receipt,edit)}
            sendPage(view,MotionEvent.ACTION_DOWN,180f,280f,10)
            sendPage(view,MotionEvent.ACTION_MOVE,420f,280f,20)
            sendPage(view,MotionEvent.ACTION_MOVE,420f,420f,30)
            sendPage(view,MotionEvent.ACTION_MOVE,180f,420f,40)
            sendPage(view,MotionEvent.ACTION_UP,180f,280f,50)
            assertEquals(listOf(text),selected)
            sendPage(view,MotionEvent.ACTION_DOWN,250f,330f,60)
            sendPage(view,MotionEvent.ACTION_MOVE,350f,430f,70)
            sendPage(view,MotionEvent.ACTION_UP,350f,430f,80)
            assertEquals(300f,selected.single().x,0.01f)
            assertEquals(view.elements,selected)
            // Undo/delete from outside the View must invalidate the former selection.
            view.bind(3L,emptyList(),emptyList())
            assertTrue(selected.isEmpty())
            view.deleteSelection()
            assertTrue(view.elements.isEmpty())
        }
    }

    // This size makes the fitted canonical page exactly 1:1, with a 16px gutter.
    private fun pageView() = InkCanvasView(InstrumentationRegistry.getInstrumentation().targetContext).apply {
        layout(0, 0, 1032, 1446)
        paper = Paper.BLANK
        inkColor = Color.BLACK
        inkWidth = 12f
        eraserRadius = 20f
    }
    private fun horizontalStroke() = Stroke(tool = Tool.PEN, color = Color.BLACK, width = 12f,
        points = listOf(InkPoint(200f, 700f, 1f, 1), InkPoint(800f, 700f, 1f, 2)), paintOrder = 10L)
    private fun draw(view: InkCanvasView) = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also {
        view.draw(Canvas(it))
    }
    private fun assertPixel(view: InkCanvasView, x: Int, y: Int, color: Int) {
        val bitmap = draw(view)
        try { assertEquals(color, bitmap.getPixel(x + 16, y + 16)) } finally { bitmap.recycle() }
    }
    private fun sendPage(view: InkCanvasView, action: Int, x: Float, y: Float, time: Long,
                         type: Int = MotionEvent.TOOL_TYPE_STYLUS) {
        sendTool(view, action, x + 16f, y + 16f, time, type)
    }
    private fun send(view: InkCanvasView,action: Int,x: Float,y: Float,time: Long) {
        sendTool(view, action, x, y, time, MotionEvent.TOOL_TYPE_STYLUS)
    }
    private fun sendTool(view: InkCanvasView,action: Int,x: Float,y: Float,time: Long,type: Int) {
        val properties=MotionEvent.PointerProperties().apply {id=7;toolType=type}
        val coords=MotionEvent.PointerCoords().apply {this.x=x;this.y=y;pressure=0.75f;size=0.1f}
        val event=MotionEvent.obtain(0,time,action,1,arrayOf(properties),arrayOf(coords),0,0,1f,1f,0,0,InputDevice.SOURCE_STYLUS,0)
        view.onTouchEvent(event);event.recycle()
    }
}
