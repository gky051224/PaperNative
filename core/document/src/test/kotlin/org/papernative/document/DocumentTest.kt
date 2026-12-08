package org.papernative.document

import org.junit.Assert.*
import org.junit.Test
import org.papernative.model.*
import java.io.*
import java.util.zip.*

class DocumentTest {
    private fun stroke(id: String="stroke",order: Long=1)=Stroke(id,Tool.PEN,0xff123456.toInt(),3f,listOf(InkPoint(10f,20f,0.5f,1),InkPoint(30f,40f,1f,2)),order)
    private fun book(strokes: List<Stroke> = listOf(stroke()))=ArchivedNotebook(Notebook("book","笔记 Test",123),listOf(ArchivedPage(NotePage("page","book",0,Paper.GRID),strokes)))
    @Test fun codecRoundTripPreservesRawSamples() { val s=stroke();assertEquals(s,StrokeCodec.decode(StrokeCodec.encode(s))) }
    @Test fun codecRejectsTruncatedPayload() {reject {StrokeCodec.decode(StrokeCodec.encode(stroke()).dropLast(1).toByteArray())} }
    @Test fun codecRejectsTrailingBytes() {reject {StrokeCodec.decode(StrokeCodec.encode(stroke())+byteArrayOf(0))} }
    @Test fun invalidPressureAndNanRejected() {
        reject {InkPoint(Float.NaN,0f,1f,0)};reject {InkPoint(0f,0f,2f,0)}
        reject {stroke().copy(width=Float.POSITIVE_INFINITY)}
        reject {stroke().copy(points=emptyList())}
    }
    @Test fun timestampsMustBeMonotonic() {reject {stroke().copy(points=stroke().points.reversed())} }
    @Test fun undoRedoRestoresPaintOrder() {
        val a=stroke("a",1);val b=stroke("b",2);val history=EditHistory()
        val erase=StrokeEdit(removed=listOf(a));history.record(erase)
        assertEquals(listOf(b),erase.applyTo(listOf(a,b)))
        val undone=requireNotNull(history.undo()).applyTo(listOf(b));assertEquals(listOf(a,b),undone)
        assertEquals(listOf(b),requireNotNull(history.redo()).applyTo(undone))
    }
    @Test fun newEditInvalidatesRedo() {
        val h=EditHistory();h.record(StrokeEdit(added=listOf(stroke())));h.undo()
        h.record(StrokeEdit(added=listOf(stroke("other"))));assertFalse(h.canRedo)
    }
    @Test fun historyIsBounded() {val h=EditHistory(2);repeat(4){h.record(StrokeEdit())};assertNotNull(h.undo());assertNotNull(h.undo());assertNull(h.undo())}
    @Test fun transformRoundTripAndZoomAnchor() {
        val v=ViewportTransform();v.fit(1600f,900f)
        val p=v.toPage(400f,300f);v.zoom(2f,400f,300f)
        assertEquals(p.first,v.toPage(400f,300f).first,0.001f);assertEquals(p.second,v.toPage(400f,300f).second,0.001f)
        v.pan(20f,-10f);val screen=v.toScreen(120f,200f);val doc=v.toPage(screen.first,screen.second)
        assertEquals(120f,doc.first,0.001f);assertEquals(200f,doc.second,0.001f)
    }
    @Test fun segmentHitNotOnlySampleHit() {assertTrue(strokeTouches(stroke(),20f,30f,1f));assertFalse(strokeTouches(stroke(),300f,300f,1f))}
    @Test fun archiveRoundTripCreatesIndependentIds() {
        val original=book();val bytes=ByteArrayOutputStream();NotebookArchive.write(original,bytes)
        val restored=NotebookArchive.read(ByteArrayInputStream(bytes.toByteArray()))
        assertEquals(original.notebook.title,restored.notebook.title);assertNotEquals(original.notebook.id,restored.notebook.id)
        assertEquals(Paper.GRID,restored.pages[0].page.paper)
        assertEquals(stroke().points,restored.pages[0].strokes[0].points)
        assertNotEquals(stroke().id,restored.pages[0].strokes[0].id)
    }
    @Test fun archiveSupportsEmptyPage() {
        val bytes=ByteArrayOutputStream();NotebookArchive.write(book(emptyList()),bytes)
        assertTrue(NotebookArchive.read(ByteArrayInputStream(bytes.toByteArray())).pages[0].strokes.isEmpty())
    }
    @Test fun archiveRejectsTraversalAndUnexpectedEntries() {
        val bytes=ByteArrayOutputStream();ZipOutputStream(bytes).use {zip->zip.putNextEntry(ZipEntry("../escape"));zip.write(byteArrayOf(1));zip.closeEntry()}
        reject {NotebookArchive.read(ByteArrayInputStream(bytes.toByteArray()))}
    }
    @Test fun archiveRejectsChecksumMismatch() {
        val bytes=ByteArrayOutputStream();ZipOutputStream(bytes).use {zip->
            zip.putNextEntry(ZipEntry("document.bin"));zip.write(byteArrayOf(1,2,3));zip.closeEntry()
            zip.putNextEntry(ZipEntry("sha256.bin"));zip.write(ByteArray(32));zip.closeEntry()
        };reject {NotebookArchive.read(ByteArrayInputStream(bytes.toByteArray()))}
    }
    @Test fun archiveRejectsDuplicatedStrokeIds() {
        val bytes=ByteArrayOutputStream();NotebookArchive.write(book(listOf(stroke(),stroke())),bytes)
        reject {NotebookArchive.read(ByteArrayInputStream(bytes.toByteArray()))}
    }
    @Test fun archiveRejectsMissingPayload() {val bytes=ByteArrayOutputStream();ZipOutputStream(bytes).use {};reject {NotebookArchive.read(ByteArrayInputStream(bytes.toByteArray()))}}
    private fun reject(block:()->Unit) {try {block();fail("Expected invalid input to fail")} catch(_: IllegalArgumentException) {} catch(_: EOFException) {} }
}
