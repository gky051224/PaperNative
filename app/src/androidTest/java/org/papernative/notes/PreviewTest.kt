package org.papernative.notes

import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.pdf.PdfDocument
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.papernative.document.StrokeEdit
import org.papernative.model.*
import org.papernative.notes.data.*
import org.papernative.notes.pdf.PdfService
import org.papernative.notes.preview.*
import org.papernative.notes.render.BitmapBudget
import java.io.File

@RunWith(AndroidJUnit4::class)
class PreviewTest {
    @Test fun lightweightSummariesAndSinglePageSnapshotNeverDecodeSiblingBlobs()=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=Room.inMemoryDatabaseBuilder(context,NotesDatabase::class.java).build()
        try {
            val repo=NoteRepository(db)
            val folder=repo.createFolder("Colors",null,"blue")
            assertEquals("blue",repo.folders.first().single().colorKey)
            val book=repo.create("Book",folder)
            val first=repo.pages(book).single()
            val second=repo.addPage(book,Paper.GRID)
            val other=repo.create("Unrelated")
            val foreignPage=repo.pages(other).single()
            db.notes().insertStroke(StrokeRow("poison",second.id,0,byteArrayOf(0,1)))
            var summary=repo.librarySummaries.first().single {it.notebook.id==book}
            assertEquals(2,summary.pageCount)
            assertEquals(first,summary.firstPage!!.page)
            assertNotNull(repo.pageSnapshot(book,first.id))
            assertNull(repo.pageSnapshot(book,foreignPage.id))
            assertNull(repo.pageSnapshot(other,first.id))
            repo.paper(first.id,Paper.BLANK)
            val revised=repo.observePageRevisions(book).first()
            assertEquals(1L,revised.first().page.revision)
            assertEquals(Paper.BLANK,revised.first().page.paper)
            repo.trashPage(first.id,true)
            summary=repo.librarySummaries.first().single {it.notebook.id==book}
            assertEquals(1,summary.pageCount)
            assertEquals(second.id,summary.firstPage!!.page.id)
            assertNull(repo.pageSnapshot(book,first.id))
            repo.trashNotebook(book,true)
            assertTrue(repo.observePageRevisions(book).first().isEmpty())
            assertNull(repo.pageSnapshot(book,second.id))
        } finally {db.close()}
    }

    @Test fun restoringNotebookFromTrashedFolderUsesRootAndActivePageLimitMatchesArchive()=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=Room.inMemoryDatabaseBuilder(context,NotesDatabase::class.java).build()
        try {
            val repo=NoteRepository(db)
            val root=repo.createFolder("Root",null)
            val folder=repo.createFolder("Child",root,"rose")
            val book=repo.create("Recovered",folder)
            repo.trashNotebook(book,true)
            repo.trashFolder(folder,true)
            assertEquals(folder,repo.notebooks.first().single().folderId)
            repo.trashNotebook(book,false)
            assertNull(repo.notebooks.first().single().folderId)
            val original=repo.pages(book).single()
            // Fixture insertion is intentionally direct; exercise the repository boundary once.
            repeat(1999) {db.notes().insertPage(PageRow("limit-$it",book,it+1,Paper.BLANK.name))}
            expectRejected {repo.addPage(book,Paper.GRID)}
            repo.trashPage(original.id,true)
            val added=repo.addPage(book,Paper.GRID)
            assertEquals(2000,repo.librarySummaries.first().single().pageCount)
            expectRejected {repo.trashPage(original.id,false)}
            assertEquals(added.id,repo.pages(book).filterNot {it.trashed}.last().id)
            assertEquals(2000,repo.snapshot(book).pages.size)
        } finally {db.close()}
    }

    @Test fun previewsTrackDatabaseRevisionDeduplicateAndNeverRecyclePublishedFrames()=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=Room.inMemoryDatabaseBuilder(context,NotesDatabase::class.java).build()
        val budget=BitmapBudget(8L*1024*1024)
        val repo=NoteRepository(db)
        val service=PreviewService(context,repo,PdfService(context,AttachmentStore(context)),budget,memoryLimitBytes=1024L*1024)
        try {
            val book=repo.create("Preview")
            val page=repo.pages(book).single()
            val request=PreviewRequest(book,page.id,100,142)
            val results=mutableListOf<PreviewState>()
            val subscription=launch(start=CoroutineStart.UNDISPATCHED) {service.observe(request).collect {results+=it}}
            val first=withTimeout(5000) {service.observe(request).first {it.bitmap!=null}}
            val duplicate=withTimeout(5000) {service.observe(request).first {it.bitmap!=null}}
            assertSame(first.bitmap,duplicate.bitmap)
            assertEquals(0L,first.key!!.revision)
            val stroke=Stroke(tool=Tool.PEN,color=Color.RED,width=80f,
                points=listOf(InkPoint(500f,700f,1f,1)))
            repo.apply(page.id,StrokeEdit(added=listOf(stroke)))
            val next=withTimeout(5000) {service.observe(request).first {it.bitmap!=null && it.key?.revision==1L}}
            assertNotEquals(first.key,next.key)
            assertEquals(Color.RED,next.bitmap!!.getPixel(50,70))
            assertFalse(first.bitmap!!.isRecycled)
            subscription.cancelAndJoin()
            budget.trimCaches()
            assertFalse(next.bitmap!!.isRecycled)
            val other=repo.create("Other")
            val wrong=withTimeout(5000) {service.observe(request.copy(notebookId=other)).first()}
            assertNull(wrong.bitmap)
            assertNull(wrong.key)
            assertFalse(wrong.failed)
            assertTrue(results.none {it.key!=null && it.key.notebookId!=book})
        } finally {service.close();db.close()}
    }

    @Test fun previewUsesPdfAndImageSourcesThroughSharedCompositor()=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=Room.inMemoryDatabaseBuilder(context,NotesDatabase::class.java).build()
        val store=AttachmentStore(context)
        val repo=NoteRepository(db)
        val service=PreviewService(context,repo,PdfService(context,store),BitmapBudget())
        val assets=mutableListOf<Asset>()
        try {
            val bytes=ByteArrayOutputStream().use {output->
                val document=PdfDocument()
                try {
                    val p=document.startPage(PdfDocument.PageInfo.Builder(1000,1414,1).create())
                    p.canvas.drawColor(Color.BLUE);document.finishPage(p);document.writeTo(output)
                } finally {document.close()}
                output.toByteArray()
            }
            val pdf=store.publish(ByteArrayInputStream(bytes),"application/pdf").also {assets+=it}
            val book=repo.createPdf("Composited preview",null,pdf,1)
            val page=repo.pages(book).single()
            val imageBytes=ByteArrayOutputStream().use {output->
                val bitmap=Bitmap.createBitmap(8,8,Bitmap.Config.ARGB_8888)
                try {bitmap.eraseColor(Color.YELLOW);bitmap.compress(Bitmap.CompressFormat.PNG,100,output)} finally {bitmap.recycle()}
                output.toByteArray()
            }
            val image=store.publish(ByteArrayInputStream(imageBytes),"image/png").also {assets+=it}
            repo.registerAsset(image)
            repo.apply(page.id,StrokeEdit(addedElements=listOf(PageElement(kind=ElementKind.IMAGE,
                x=100f,y=100f,width=200f,height=200f,assetId=image.id))))
            val state=withTimeout(5000) {service.observe(PreviewRequest(book,page.id,100,142)).first {it.bitmap!=null || it.failed}}
            assertFalse(state.failed)
            assertEquals(pdf.sha256,state.key!!.pdfSha256)
            assertEquals(pdf.id,state.key.pdfAssetId)
            assertEquals(Color.YELLOW,state.bitmap!!.getPixel(20,20))
            assertEquals(Color.BLUE,state.bitmap.getPixel(70,70))
        } finally {service.close();db.close();assets.forEach {store.deleteUnreferenced(it)}}
    }

    @Test fun diskCacheReusesExactRevisionAndIsBoundedWhileCardFailuresStayLocal()=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=Room.inMemoryDatabaseBuilder(context,NotesDatabase::class.java).build()
        val repo=NoteRepository(db)
        val pdf=PdfService(context,AttachmentStore(context))
        val budget=BitmapBudget()
        val book=repo.create("Disk preview")
        val page=repo.pages(book).single()
        val request=PreviewRequest(book,page.id,73,103)
        var service=PreviewService(context,repo,pdf,budget,diskLimitBytes=4096,memoryLimitBytes=0)
        try {
            val initial=withTimeout(5000) {service.observe(request).first {it.bitmap!=null}}
            service.close()
            // No revision change: a valid disk preview must not decode even this page's BLOB.
            db.notes().insertStroke(StrokeRow("corrupt-preview",page.id,0,byteArrayOf(0,1)))
            service=PreviewService(context,repo,pdf,budget,diskLimitBytes=4096,memoryLimitBytes=0)
            val cached=withTimeout(5000) {service.observe(request).first {it.bitmap!=null || it.failed}}
            assertNotNull(cached.bitmap)
            assertEquals(initial.key,cached.key)
            repo.paper(page.id,Paper.GRID)
            val failed=withTimeout(5000) {service.observe(request).first {it.failed}}
            assertEquals(1L,failed.key!!.revision)
            assertNull(failed.bitmap)
            val healthy=repo.create("Healthy")
            val healthyPage=repo.pages(healthy).single()
            withTimeout(5000) {service.observe(PreviewRequest(healthy,healthyPage.id,73,103)).first {it.bitmap!=null}}
            val directory=File(context.cacheDir,"page-previews-v1")
            assertTrue(directory.listFiles().orEmpty().filter {it.extension=="png"}.sumOf {it.length()}<=4096)
            assertFalse(initial.bitmap!!.isRecycled)
        } finally {service.close();db.close()}
    }

    @Test fun cancelledQueuedPreviewsLeaveNoReservationsAndTinyBudgetFailsOnlyOneCard()=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=Room.inMemoryDatabaseBuilder(context,NotesDatabase::class.java).build()
        val repo=NoteRepository(db)
        val budget=BitmapBudget(1024)
        val service=PreviewService(context,repo,PdfService(context,AttachmentStore(context)),budget)
        try {
            val book=repo.create("Cancellation")
            val page=repo.pages(book).single()
            budget.gate.lock()
            val job=launch {service.observe(PreviewRequest(book,page.id,100,142)).collect()}
            yield()
            job.cancelAndJoin()
            budget.gate.unlock()
            val failed=withTimeout(5000) {service.observe(PreviewRequest(book,page.id,100,142)).first {it.failed}}
            assertNull(failed.bitmap)
            assertEquals(0L,budget.usedBytes())
            val small=withTimeout(5000) {service.observe(PreviewRequest(book,page.id,8,11)).first {it.bitmap!=null || it.failed}}
            assertNotNull(small.bitmap)
        } finally {service.close();db.close()}
    }

    private suspend fun expectRejected(block:suspend ()->Unit) {
        try {block();fail("Expected repository guard") } catch(_:IllegalArgumentException) { }
    }
}
