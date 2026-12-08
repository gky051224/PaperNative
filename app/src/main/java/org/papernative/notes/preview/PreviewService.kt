package org.papernative.notes.preview

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock
import org.papernative.model.*
import org.papernative.notes.data.*
import org.papernative.notes.pdf.PdfService
import org.papernative.notes.render.BitmapBudget
import org.papernative.notes.render.PageContentRenderer
import java.io.Closeable
import java.io.File
import java.security.MessageDigest
import java.util.LinkedHashMap
import kotlin.coroutines.coroutineContext
import kotlin.math.sqrt

data class PreviewRequest(val notebookId:String,val pageId:String,val width:Int,val height:Int) {
    init { require(width in 1..512 && height in 1..724) }
}
data class PreviewKey(
    val notebookId:String,val pageId:String,val revision:Long,val paper:Paper,
    val pdfAssetId:String?,val pdfPageIndex:Int,val pdfSha256:String?,
    val width:Int,val height:Int,val rendererVersion:Int=1,
)
data class PreviewState(val key:PreviewKey?=null,val bitmap:Bitmap?=null,val failed:Boolean=false)

/** Visible consumers own subscriptions, not editor sessions. No model.open or whole-book reads.
 * All allocation/decode work shares the editor's background gate and budget. Published bitmaps
 * are immutable by convention and GC-owned: cache eviction NEVER recycles a published bitmap.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PreviewService(
    context:Context,
    private val repository:NoteRepository,
    private val pdf:PdfService,
    private val budget:BitmapBudget,
    private val diskLimitBytes:Long=32L*1024*1024,
    private val memoryLimitBytes:Long=8L*1024*1024,
):Closeable {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val directory=File(context.cacheDir,"page-previews-v1")
    private val owner="preview-${newId()}"
    private val lock=Any()
    private var closed=false
    private class Entry(val key:PreviewKey) {
        val state=MutableStateFlow(PreviewState(key))
        var subscribers=0
        var job:Job?=null
        var handle:BitmapBudget.Handle?=null
    }
    private val entries=LinkedHashMap<PreviewKey,Entry>(16,0.75f,true)

    init {
        require(diskLimitBytes>=0 && memoryLimitBytes>=0)
        budget.registerTrimmer(owner) { trimMemory() }
        scope.launch { budget.gate.withLock { if(directory.isDirectory) {directory.listFiles()?.filter {it.extension=="tmp"}?.forEach {it.delete()};trimDisk()} } }
    }

    /** Revalidates against DB revisions even when the editor never opened this notebook.
     * Each request's flow is isolated by notebook+page; flatMapLatest cancels obsolete work.
     */
    fun observe(request:PreviewRequest):Flow<PreviewState> =
        repository.observePageRevision(request.notebookId,request.pageId).distinctUntilChanged().flatMapLatest { revision ->
            if(revision==null) flowOf(PreviewState()) else observeKey(key(request,revision))
        }.catch { error ->
            if(error is CancellationException) throw error
            emit(PreviewState(failed=true))
        }

    private fun key(request:PreviewRequest,revision:PageRevision)=PreviewKey(
        request.notebookId,request.pageId,revision.page.revision,revision.page.paper,
        revision.page.pdfAssetId,revision.page.pdfPageIndex,revision.pdfSha256,request.width,request.height,
    )

    private fun observeKey(key:PreviewKey):Flow<PreviewState> = flow {
        val entry=synchronized(lock) {
            check(!closed) { "Preview service closed" }
            entries.getOrPut(key) { Entry(key) }.also { e ->
                e.subscribers++
                if(e.job==null) e.job=scope.launch { render(e) }
            }
        }
        try { emitAll(entry.state.asStateFlow()) }
        finally { synchronized(lock) {
            entry.subscribers--
            if(entry.subscribers==0 && entry.state.value.bitmap==null) {
                entry.job?.cancel();if(entries[key]===entry) entries.remove(key)
            }
            trimMemoryLocked(false)
        } }
    }

    private suspend fun render(entry:Entry) {
        var output:Bitmap?=null
        var reservation:BitmapBudget.Reservation?=null
        try {
            // One low-priority background task at a time, including PDF/image native decoding.
            yield()
            budget.gate.withLock {
                coroutineContext.ensureActive()
                val k=entry.key
                reservation=budget.reserve(k.width.toLong()*k.height*4)
                    ?: throw IllegalStateException("Preview budget unavailable")
                output=readDisk(k)
                if(output==null) {
                    val snapshot=repository.pageSnapshot(k.notebookId,k.pageId)
                        ?: throw IllegalStateException("Page unavailable")
                    val revision=PageRevision(snapshot.page,snapshot.assets.firstOrNull {it.id==snapshot.page.pdfAssetId}?.sha256)
                    if(key(PreviewRequest(k.notebookId,k.pageId,k.width,k.height),revision)!=k) return@withLock
                    output=draw(snapshot,k)
                    coroutineContext.ensureActive()
                    writeDisk(k,requireNotNull(output))
                }
                coroutineContext.ensureActive()
                synchronized(lock) {
                    if(closed || entries[k]!==entry || entry.subscribers==0) return@synchronized
                    val bitmap=requireNotNull(output)
                    val handle=reservation!!.publish(bitmap)
                        ?: throw IllegalStateException("Preview exceeds budget")
                    reservation=null
                    entry.handle=handle
                    entry.state.value=PreviewState(k,bitmap)
                    output=null // Published ownership transferred; never recycle after this point.
                    trimMemoryLocked(false)
                }
            }
        } catch(error:CancellationException) { throw error }
        catch(_:Exception) { entry.state.value=PreviewState(entry.key,failed=true) }
        finally { output?.recycle();reservation?.close() }
    }

    private suspend fun draw(snapshot:PageSnapshot,key:PreviewKey):Bitmap {
        var background:Bitmap?=null
        val images=linkedMapOf<String,Bitmap>()
        val temporaries=mutableListOf<BitmapBudget.Reservation>()
        var result:Bitmap?=null
        try {
            if(snapshot.page.pdfAssetId!=null) {
                val side=maxOf(key.height,512)
                // PdfService currently clamps to >=512 and renders canonical document aspect.
                temporaries+=budget.reserve((PAGE_WIDTH*side/PAGE_HEIGHT).toInt().toLong()*side*4)
                    ?: throw IllegalStateException("PDF preview budget unavailable")
                background=pdf.render(snapshot.page,side)
            }
            val ids=snapshot.elements.filter {it.kind==ElementKind.IMAGE}.mapNotNull {it.assetId}.distinct()
            val side=minOf(256,maxOf(key.width,key.height),sqrt((budget.availableBytes()/8.0)/ids.size.coerceAtLeast(1)).toInt())
            if(ids.isNotEmpty() && side<1) throw IllegalStateException("Image preview budget unavailable")
            for(id in ids) {
                coroutineContext.ensureActive()
                // Include the oriented copy while image() owns its unrotated decode.
                temporaries+=budget.reserve((side+2L)*(side+2L)*8) ?: throw IllegalStateException("Image preview budget unavailable")
                images[id]=pdf.image(id,side)
            }
            coroutineContext.ensureActive()
            result=Bitmap.createBitmap(key.width,key.height,Bitmap.Config.ARGB_8888)
            val canvas=Canvas(result)
            canvas.scale(key.width/PAGE_WIDTH,key.height/PAGE_HEIGHT)
            PageContentRenderer.draw(canvas,snapshot.page.paper,snapshot.strokes,snapshot.elements,background,images)
            coroutineContext.ensureActive()
            return requireNotNull(result).also {result=null}
        } finally {
            result?.recycle();background?.recycle();images.values.forEach {it.recycle()};temporaries.forEach {it.close()}
        }
    }

    private fun diskFile(key:PreviewKey):File {
        // Length-prefixed fields avoid delimiter collisions, including nullable PDF references.
        val fields=listOf(key.notebookId,key.pageId,key.revision.toString(),key.paper.name,key.pdfAssetId,
            key.pdfPageIndex.toString(),key.pdfSha256,key.width.toString(),key.height.toString(),key.rendererVersion.toString())
        val text=fields.joinToString("") {it?.let {value->"${value.length}:$value"} ?: "-1:"}
        val digest=MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return File(directory,digest.joinToString("") {"%02x".format(it.toInt() and 255)}+".png")
    }
    private fun readDisk(key:PreviewKey):Bitmap? {
        val file=diskFile(key)
        if(!file.isFile) return null
        return try {
            val bounds=BitmapFactory.Options().apply {inJustDecodeBounds=true}
            BitmapFactory.decodeFile(file.path,bounds)
            if(bounds.outWidth!=key.width || bounds.outHeight!=key.height) {file.delete();null}
            else BitmapFactory.decodeFile(file.path,BitmapFactory.Options().apply {inPreferredConfig=Bitmap.Config.ARGB_8888})
                .also {if(it==null) file.delete() else file.setLastModified(System.currentTimeMillis())}
        } catch(_:Exception) {file.delete();null}
    }
    private suspend fun writeDisk(key:PreviewKey,bitmap:Bitmap) {
        if(diskLimitBytes==0L) return
        // Disk failure must not hide an otherwise valid card.
        try {
            if(!directory.isDirectory && !directory.mkdirs()) return
            val target=diskFile(key)
            val temporary=File(directory,"${target.name}.${newId()}.tmp")
            try {
                temporary.outputStream().buffered().use {check(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))}
                coroutineContext.ensureActive()
                if(!temporary.renameTo(target)) temporary.delete()
                trimDisk()
            } finally {temporary.delete()}
        } catch(error:CancellationException) {throw error} catch(_:Exception) { }
    }
    private fun trimDisk() {
        val files=directory.listFiles()?.filter {it.extension=="png"}?.sortedBy {it.lastModified()} ?: return
        var bytes=files.sumOf {it.length()}
        for(file in files) {if(bytes<=diskLimitBytes) break;val size=file.length();if(file.delete()) bytes-=size}
    }
    private fun trimMemory()=synchronized(lock) {trimMemoryLocked(true)}
    private fun trimMemoryLocked(allIdle:Boolean) {
        var bytes=entries.values.sumOf {it.handle?.bitmap?.allocationByteCount?.toLong() ?: 0L}
        val iterator=entries.entries.iterator()
        while(iterator.hasNext()) {
            val entry=iterator.next().value
            if(entry.subscribers!=0) continue
            if(!allIdle && bytes<=memoryLimitBytes && entries.size<=48) break
            entry.job?.cancel()
            entry.handle?.let {bytes-=it.bitmap.allocationByteCount;it.release()}
            entry.state.value=PreviewState(entry.key)
            iterator.remove()
        }
    }
    override fun close() {
        synchronized(lock) {
            if(closed) return
            closed=true;scope.cancel()
            entries.values.forEach {it.handle?.release();it.state.value=PreviewState(it.key)}
            entries.clear()
        }
        budget.removeTrimmer(owner)
    }
}
