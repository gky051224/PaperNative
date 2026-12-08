package org.papernative.notes

import android.app.Application
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.papernative.model.*
import org.papernative.notes.data.*
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class LargePdfWorkflowTest {
    @Test fun pdfAboveOldByteLimitImportsBacksUpAndRestoresIdenticalSource()=runBlocking {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val context=instrumentation.targetContext
        val prefix="large-pdf-${newId()}"
        val source=File(context.cacheDir,"$prefix.pdf")
        val backup=File(context.cacheDir,"$prefix.paper")
        val db=NotesDatabase.open(context)
        val owned=mutableListOf<String>()
        val assets=mutableListOf<String>()
        val viewModels=ViewModelStore()
        lateinit var vm:EditorViewModel
        fun main(block:()->Unit)=instrumentation.runOnMainSync(block)
        suspend fun idle() {withTimeout(120_000) {vm.state.first {!it.busy}};instrumentation.waitForIdleSync();assertFalse(vm.state.value.message,vm.state.value.error)}
        try {
            val pdf=PdfDocument()
            try {
                val page=pdf.startPage(PdfDocument.PageInfo.Builder(595,842,1).create())
                page.canvas.drawText("Large original PDF",50f,80f,Paint().apply {textSize=20f})
                pdf.finishPage(page);source.outputStream().use {pdf.writeTo(it)}
            } finally {pdf.close()}
            // A valid unreferenced stream object appended via an incremental PDF revision. The
            // original xref offsets remain valid, /Prev points back, and the new EOF stays at end.
            val old=source.readBytes().toString(Charsets.ISO_8859_1)
            val root=Regex("/Root\\s+(\\d+)\\s+(\\d+)\\s+R").find(old) ?: error("Missing root")
            val oldSize=Regex("/Size\\s+(\\d+)").findAll(old).last().groupValues[1].toInt()
            val previous=Regex("startxref\\s+(\\d+)").findAll(old).last().groupValues[1]
            val length=129L*1024*1024
            RandomAccessFile(source,"rw").use {file->
                file.seek(file.length());val objectOffset=file.filePointer
                file.writeBytes("\n$oldSize 0 obj\n<< /Length $length >>\nstream\n")
                val block=ByteArray(65536) {32};var left=length
                while(left>0) {currentCoroutineContext().ensureActive();val n=minOf(left,block.size.toLong()).toInt();file.write(block,0,n);left-=n}
                file.writeBytes("\nendstream\nendobj\n");val xref=file.filePointer
                file.writeBytes("xref\n$oldSize 1\n${objectOffset.toString().padStart(10,'0')} 00000 n \ntrailer\n<< /Size ${oldSize+1} /Root ${root.groupValues[1]} ${root.groupValues[2]} R /Prev $previous >>\nstartxref\n$xref\n%%EOF\n")
            }
            assertTrue(source.length()>128L*1024*1024)
            val expected=sha(source)
            main {vm=EditorViewModel(context.applicationContext as Application);viewModels.put("large",vm)}
            idle();main {vm.importPdfs(listOf(Uri.fromFile(source)))};idle()
            val imported=db.notes().observeNotebooks().first().single {it.title==prefix};owned+=imported.id
            val original=NoteRepository(db).snapshot(imported.id);assets+=original.assets.map {it.id}
            assertEquals(source.length(),original.assets.single().bytes)
            assertEquals(expected,original.assets.single().sha256)
            main {vm.dismissMessage();vm.open(imported.id)};idle()
            main {assertNotNull(vm.addStroke(Stroke(tool=Tool.PEN,color=0xff235080.toInt(),width=3f,points=listOf(InkPoint(20f,20f,1f,1),InkPoint(60f,60f,1f,2)))))}
            withTimeout(30_000) {vm.state.first {it.pending==0 && !it.busy}}
            main {vm.export(Uri.fromFile(backup))};idle();assertEquals("backup_ok",vm.state.value.message)
            main {vm.dismissMessage();vm.import(Uri.fromFile(backup))};idle()
            assertEquals("import_ok",vm.state.value.message)
            val restoredId=requireNotNull(vm.state.value.notebookId);assertNotEquals(imported.id,restoredId);owned+=restoredId
            val restored=NoteRepository(db).snapshot(restoredId);assets+=restored.assets.map {it.id}
            assertEquals(1,restored.pages.single().strokes.size)
            val asset=restored.assets.single()
            assertEquals(expected,sha(AttachmentStore(context).file(asset.id)))
        } finally {
            main {viewModels.clear()}
            withContext(NonCancellable+Dispatchers.IO) {
                // These IDs are created by this fixture; never clear the shared application DB.
                owned.forEach {db.openHelper.writableDatabase.execSQL("DELETE FROM notebooks WHERE id=?",arrayOf(it))}
                assets.distinct().forEach {id->if(db.notes().assetReferences(id)==0) {AttachmentStore(context).file(id).delete();db.openHelper.writableDatabase.execSQL("DELETE FROM assets WHERE id=?",arrayOf(id))}}
                db.close();source.delete();backup.delete()
            }
        }
    }
    private fun sha(file:File):String {
        val digest=MessageDigest.getInstance("SHA-256")
        file.inputStream().use {input->val buffer=ByteArray(65536);while(true) {val n=input.read(buffer);if(n<0) break;digest.update(buffer,0,n)}}
        return digest.digest().joinToString("") {"%02x".format(it)}
    }
}
