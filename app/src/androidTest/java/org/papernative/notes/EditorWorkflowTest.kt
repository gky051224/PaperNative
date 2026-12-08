package org.papernative.notes

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.papernative.document.NotebookArchive
import org.papernative.document.StrokeEdit
import org.papernative.model.*
import java.io.File

/** Exercises production ViewModel jobs and file streams, not only repository helpers.
 * file:// fixtures intentionally do not stand in for the separate system-picker smoke test. */
@RunWith(AndroidJUnit4::class)
class EditorWorkflowTest {
    private val instrumentation=InstrumentationRegistry.getInstrumentation()
    private fun main(block:()->Unit)=instrumentation.runOnMainSync(block)
    private suspend fun idle(model:EditorViewModel) {
        withTimeout(30_000) {while(model.state.value.busy || model.state.value.pending>0) {delay(25)}}
        instrumentation.waitForIdleSync()
        assertFalse(model.state.value.error)
    }
    @Test fun mixedPdfBatchImageTextBackupRestoreAndPdfExport()=runBlocking {
        val context=instrumentation.targetContext
        val dir=File(context.cacheDir,"workflow-${newId()}").apply {check(mkdirs())}
        var model:EditorViewModel?=null
        try {
            val first=File(dir,"First.pdf");makePdf(first,Color.YELLOW)
            val second=File(dir,"Second.pdf");makePdf(second,Color.CYAN)
            val broken=File(dir,"Broken.pdf").apply {writeText("not a PDF")}
            main {model=EditorViewModel(context.applicationContext as Application)}
            val vm=requireNotNull(model);idle(vm)
            val before=vm.state.value.notebooks.map {it.id}.toSet()
            main {vm.importPdfs(listOf(Uri.fromFile(first),Uri.fromFile(broken),Uri.fromFile(second),Uri.fromFile(first)))}
            idle(vm)
            val imported=vm.state.value.notebooks.filter {it.id !in before}
            assertEquals(2,imported.size)
            val result=requireNotNull(vm.state.value.message)
            assertTrue(result.contains("✓ First.pdf"));assertTrue(result.contains("✓ Second.pdf"));assertTrue(result.contains("✗ Broken.pdf"))
            main {vm.dismissMessage();vm.open(imported.first {it.title=="First"}.id)};idle(vm)
            assertEquals(1,vm.state.value.pages.size)
            assertNotNull(vm.state.value.pages.single().pdfAssetId)
            main {vm.setText("Workflow text",size=32f)};idle(vm)
            val image=File(dir,"image.png")
            val bitmap=Bitmap.createBitmap(100,80,Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.MAGENTA);image.outputStream().use {assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))};bitmap.recycle()
            main {vm.addImage(Uri.fromFile(image))};idle(vm)
            val stroke=Stroke(tool=Tool.PEN,color=Color.RED,width=9f,points=listOf(InkPoint(100f,700f,1f,1),InkPoint(800f,700f,1f,2)))
            main {assertNotNull(vm.edit(StrokeEdit(added=listOf(stroke))))};idle(vm)
            assertEquals(2,vm.state.value.elements.size)
            val backup=File(dir,"copy.paper")
            main {vm.export(Uri.fromFile(backup))};idle(vm)
            assertEquals("backup_ok",vm.state.value.message)
            assertTrue(backup.length()>0)
            val assetBytes=mutableMapOf<String,ByteArray>()
            val archive=backup.inputStream().use {NotebookArchive.read(it) {a,input->assetBytes[a.id]=input.readBytes();a}}
            assertEquals(2,archive.assets.size)
            assertEquals(2,assetBytes.size)
            assertEquals(2,archive.pages.single().elements.size)
            val exported=File(dir,"annotated.pdf")
            main {vm.dismissMessage();vm.exportPdf(Uri.fromFile(exported))};idle(vm)
            assertTrue(requireNotNull(vm.state.value.message).contains("PDF exported"))
            ParcelFileDescriptor.open(exported,ParcelFileDescriptor.MODE_READ_ONLY).use {fd->PdfRenderer(fd).use {renderer->
                assertEquals(1,renderer.pageCount)
                renderer.openPage(0).use {page->
                    val resultBitmap=Bitmap.createBitmap(1000,1414,Bitmap.Config.ARGB_8888)
                    try {page.render(resultBitmap,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        assertEquals(Color.RED,resultBitmap.getPixel(500,700))
                    } finally {resultBitmap.recycle()}
                }
            }}
            val originalId=vm.state.value.notebookId
            main {vm.dismissMessage();vm.import(Uri.fromFile(backup))};idle(vm)
            assertEquals("import_ok",vm.state.value.message)
            assertNotEquals(originalId,vm.state.value.notebookId)
            assertEquals(2,vm.state.value.elements.size)
            assertEquals(listOf(stroke.points),vm.state.value.strokes.map {it.points})
            assertNotNull(vm.state.value.pages.single().pdfAssetId)
            // Reopen persisted state rather than merely checking the optimistic StateFlow.
            val restoredId=requireNotNull(vm.state.value.notebookId)
            main {vm.dismissMessage();vm.home();vm.open(restoredId)};idle(vm)
            assertEquals(2,vm.state.value.elements.size)
            assertEquals(1,vm.state.value.strokes.size)
        } finally {
            model?.let {vm->main {vm.clearForWorkflowTest()}}
            dir.deleteRecursively()
        }
    }
    private fun makePdf(file:File,color:Int) {
        val pdf=PdfDocument()
        try {val page=pdf.startPage(PdfDocument.PageInfo.Builder(1000,1414,1).create())
            page.canvas.drawColor(color)
            page.canvas.drawText("PDF fixture",100f,100f,Paint().apply {this.color=Color.BLACK;textSize=30f})
            pdf.finishPage(page);file.outputStream().use {pdf.writeTo(it)}
        } finally {pdf.close()}
    }
}

/** No production testing hooks: invoke the lifecycle callback through the ViewModelStore. */
private fun EditorViewModel.clearForWorkflowTest() {
    androidx.lifecycle.ViewModelStore().also {it.put("workflow",this);it.clear()}
}
