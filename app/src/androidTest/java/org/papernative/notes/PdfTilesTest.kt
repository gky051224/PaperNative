package org.papernative.notes

import android.graphics.*
import android.graphics.pdf.PdfDocument
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.papernative.document.*
import org.papernative.model.*
import org.papernative.notes.data.AttachmentStore
import org.papernative.notes.ink.InkCanvasView
import org.papernative.notes.ink.NotebookCanvasView
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.papernative.notes.pdf.*
import org.papernative.notes.render.*
import java.io.File

@RunWith(AndroidJUnit4::class)
class PdfTilesTest {
    @Test fun tilesMatchDirectPdfRenderAtHighZoomAndStayUnderInk()=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val store=AttachmentStore(context)
        val source=File.createTempFile("tile-fixture-",".pdf",context.cacheDir)
        var asset:Asset?=null
        try {
            val document=PdfDocument()
            try {
                val page=document.startPage(PdfDocument.PageInfo.Builder(1000,1414,1).create())
                val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply {color=Color.BLACK;textSize=8f;strokeWidth=0.4f}
                for(y in 100..800 step 15) {page.canvas.drawText("Fine PDF letters 0123456789",100f,y.toFloat(),paint);page.canvas.drawLine(100f,y+3f,650f,y+3f,paint)}
                document.finishPage(page);source.outputStream().use {document.writeTo(it)}
            } finally {document.close()}
            asset=source.inputStream().use {store.publish(it,"application/pdf")}
            val service=PdfService(context,store)
            val tiles=PdfTileGeometry.plan(Bounds(90f,100f,200f,220f),4f)
            assertTrue(tiles.isNotEmpty())
            service.tileSession(asset.id).use {session->
                tiles.forEach {tile->
                    val bitmap=session.render(0,tile)
                    try {
                        assertEquals(tile.pixelWidth,bitmap.width)
                        assertEquals(tile.pixelHeight,bitmap.height)
                        assertTrue(bitmap.width<=516)
                        // Separate reference uses the same source but a direct platform region matrix.
                        val fd=android.os.ParcelFileDescriptor.open(store.file(asset.id),android.os.ParcelFileDescriptor.MODE_READ_ONLY)
                        android.graphics.pdf.PdfRenderer(fd).use {renderer->renderer.openPage(0).use {page->
                            val reference=Bitmap.createBitmap(bitmap.width,bitmap.height,Bitmap.Config.ARGB_8888)
                            try {
                                reference.eraseColor(Color.WHITE)
                                val m=Matrix().apply {setScale(tile.rasterScale,tile.rasterScale);postTranslate(-tile.sampleLeft.toFloat(),-tile.sampleTop.toFloat())}
                                page.render(reference,null,m,android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                assertTrue(reference.sameAs(bitmap))
                            } finally {reference.recycle()}
                        }}
                    } finally {bitmap.recycle()}
                }
            }
            val tile=PdfTileGeometry.plan(Bounds(0f,0f,100f,100f),1f).single()
            val green=Bitmap.createBitmap(tile.pixelWidth,tile.pixelHeight,Bitmap.Config.ARGB_8888).apply {eraseColor(Color.GREEN)}
            val output=Bitmap.createBitmap(1000,1414,Bitmap.Config.ARGB_8888)
            try {
                val stroke=Stroke(tool=Tool.PEN,color=Color.RED,width=20f,points=listOf(InkPoint(10f,50f,1f,1),InkPoint(90f,50f,1f,2)))
                PageContentRenderer.draw(Canvas(output),Paper.BLANK,listOf(stroke),emptyList(),pdfLayer=PdfLayerFrame(asset.id,0,listOf(PdfTileImage(tile,green))))
                assertEquals(Color.RED,output.getPixel(50,50))
                assertEquals(Color.GREEN,output.getPixel(50,100))
            } finally {green.recycle();output.recycle()}
        } finally {asset?.let {store.deleteUnreferenced(it)};source.delete()}
    }
    @Test fun budgetCountsSharedReferencesAndDoesNotRecyclePublishedImages() {
        val budget=BitmapBudget(1024)
        val bitmap=Bitmap.createBitmap(8,8,Bitmap.Config.ARGB_8888)
        val reservation=requireNotNull(budget.reserve(256))
        val handle=requireNotNull(reservation.publish(bitmap))
        budget.setExternal("view",listOf(bitmap))
        assertEquals(256L,budget.usedBytes())
        handle.release();assertEquals(256L,budget.usedBytes())
        budget.clearExternal("view");assertEquals(0L,budget.usedBytes())
        assertFalse(bitmap.isRecycled);bitmap.recycle()
    }
}
