package org.papernative.notes

import android.app.Application
import android.graphics.Bitmap
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.papernative.document.*
import org.papernative.model.*
import org.papernative.notes.data.*
import org.papernative.notes.pdf.PdfService
import org.papernative.notes.pdf.PdfTileController
import org.papernative.notes.pdf.PdfViewportRegion
import org.papernative.notes.pdf.PdfLayerFrame
import org.papernative.notes.render.BitmapBudget
import org.papernative.notes.preview.*
import org.papernative.notes.render.PageContentRenderer
import java.io.*
import kotlin.math.sqrt

private const val MAX_PENDING=64
private const val MAX_RETAINED_POINTS=500_000L
private const val MAX_EDIT_BYTES=24L*1024*1024
private const val DECODED_BYTES=48L*1024*1024

// Keep the legacy selected-page projection for existing callers. Scenes own the actual content.
data class EditorState(
    val notebooks:List<Notebook> = emptyList(),val folders:List<Folder> = emptyList(),val folderId:String?=null,val notebookId:String?=null,
    val pages:List<NotePage> = emptyList(),val pageId:String?=null,val strokes:List<Stroke> = emptyList(),val elements:List<PageElement> = emptyList(),
    val renderSequence:Long=0,val background:Bitmap?=null,val images:Map<String,Bitmap> = emptyMap(),
    val pending:Int=0,val busy:Boolean=true,val error:Boolean=false,val message:String?=null,val progress:String?=null,
    val canUndo:Boolean=false,val canRedo:Boolean=false,
    val scenes:Map<String,PageScene> = emptyMap(),val documentGeneration:Long=0,val navigationSequence:Long=0,
    val librarySummaries:List<NotebookSummary> = emptyList(),
) {
    val canNavigate get()=pending==0 && !busy && !error
    val canDraw get()=pageId!=null && !busy && !error && pending<MAX_PENDING && scenes[pageId]?.let {it.ready && !it.loading && it.loadError==null}==true
}
data class RenderReceipt(val sequence:Long,val edit:StrokeEdit,val pageId:String?=null,val documentGeneration:Long=0)

class EditorViewModel(application:Application):AndroidViewModel(application) {
    private val db=NotesDatabase.open(application)
    private val repo=NoteRepository(db)
    private val store=AttachmentStore(application)
    private val pdf=PdfService(application,store)
    private val supervisor=SupervisorJob()
    private val scope=CoroutineScope(supervisor+Dispatchers.Main.immediate)
    private val mutable=MutableStateFlow(EditorState());val state=mutable.asStateFlow()
    private data class Pending(val pageId:String,val edit:StrokeEdit)
    private data class HistoryEntry(val ordinal:Long,val edit:StrokeEdit)
    private class PageHistory {val undo=ArrayDeque<HistoryEntry>();val redo=ArrayDeque<HistoryEntry>()}
    private val queue=ArrayDeque<Pending>()
    private val histories=mutableMapOf<String,PageHistory>()
    private var historyOrdinal=0L
    private var writing=false
    private var operation:Job?=null
    private var renderJob:Job?=null
    private var visibleIds:List<String> = emptyList()
    private val loadRequests=linkedSetOf<String>()
    private val awaitedPages=linkedSetOf<String>()
    private val pageVersions=mutableMapOf<String,Long>()
    private val pageSequences=mutableMapOf<String,Long>()
    private val resourceVersions=mutableMapOf<String,Long>()
    val bitmapBudget=BitmapBudget()
    private val decodeMutex=bitmapBudget.gate
    private val previews=PreviewService(application,repo,pdf,bitmapBudget)
    private val tiles=PdfTileController(pdf,bitmapBudget,scope)
    private var pdfSubscriber:((Long,Map<String,PdfLayerFrame>)->Unit)?=null
    private var latestPdfFrames:Map<String,PdfLayerFrame> = emptyMap()
    fun attachPdfFrames(callback:((Long,Map<String,PdfLayerFrame>)->Unit)?) {
        pdfSubscriber=callback
        callback?.invoke(state.value.documentGeneration,latestPdfFrames)
    }
    fun pdfViewport(generation:Long,regions:List<PdfViewportRegion>) {
        if(generation==state.value.documentGeneration) tiles.request(generation,state.value.pages,regions)
    }
    fun preview(bookId:String,pageId:String,width:Int=160,height:Int=226):Flow<PreviewState> = previews.observe(PreviewRequest(bookId,pageId,width,height))
    private var recoveryCaptured=false
    /** Tests may suspend or throw before a save; there is no production delay. */
    internal var beforeSave:(suspend (String,StrokeEdit)->Unit)?=null

    init {
        tiles.onFrames={frames->latestPdfFrames=frames;pdfSubscriber?.invoke(state.value.documentGeneration,frames)}
        scope.launch {repo.librarySummaries.collect {summaries->publish {it.copy(librarySummaries=summaries)}}}
        scope.launch {
        try {combine(repo.notebooks,repo.folders) {books,folders->books to folders}.collect { (books,folders)->
            publish {it.copy(notebooks=books,folders=folders,busy=if(it.busy && operation==null) false else it.busy)}
        }} catch(e:CancellationException) {throw e} catch(_:Exception) {publish {it.copy(busy=false,error=true,message="Database unavailable / 数据库无法打开")}}
    }}
    private fun publish(change:(EditorState)->EditorState) {
        mutable.update {old->
            val changed=change(old)
            val next=changed.copy(scenes=changed.scenes.mapValues {(id,scene)->
                val previous=old.scenes[id]
                val resourcesChanged=scene.background!==previous?.background || scene.images!=previous?.images.orEmpty()
                val version=maxOf(scene.resourceVersion,(resourceVersions[id] ?: 0)+if(resourcesChanged) 1 else 0)
                resourceVersions[id]=version
                if(version==scene.resourceVersion) scene else scene.copy(resourceVersion=version)
            })
            val scene=next.scenes[next.pageId];val history=histories[next.pageId]
            bitmapBudget.setExternal("editor-scenes",next.scenes.values.flatMap {listOfNotNull(it.background)+it.images.values})
            next.copy(strokes=scene?.strokes.orEmpty(),elements=scene?.elements.orEmpty(),renderSequence=scene?.sequence ?: 0,
                background=scene?.background,images=scene?.images.orEmpty(),canUndo=history?.undo?.isNotEmpty()==true,canRedo=history?.redo?.isNotEmpty()==true)
        }
    }
    fun open(id:String)=action {val pages=repo.pages(id);load(id,pages,pages.first {!it.trashed}.id)}
    fun create(title:String,paper:Paper=Paper.RULED)=action {val id=repo.create(title,state.value.folderId,paper);val pages=repo.pages(id);load(id,pages,pages.first().id)}
    fun rename(title:String)=action {repo.rename(requireNotNull(state.value.notebookId),title)}
    fun folder(id:String?) {if(state.value.canNavigate) publish {it.copy(folderId=id)}}
    fun createFolder(title:String,colorKey:String="ink")=action {repo.createFolder(title,state.value.folderId,colorKey)}
    fun setFolderColor(id:String,key:String)=action {repo.setFolderColor(id,key)}
    fun renameNotebook(id:String,title:String)=action {repo.rename(id,title)}
    fun goUpFolder() {val id=state.value.folderId ?: return;folder(state.value.folders.firstOrNull {it.id==id}?.parentId)}
    fun renameFolder(id:String,title:String)=action {repo.renameFolder(id,title)}
    fun moveFolder(id:String,parent:String?)=action {repo.moveFolder(id,parent)}
    fun moveNotebook(id:String,parent:String?)=action {repo.moveNotebook(id,parent)}
    fun trashFolder(id:String,trashed:Boolean)=action {repo.trashFolder(id,trashed);if(state.value.folderId==id) publish {it.copy(folderId=null)}}
    fun home() {if(state.value.canNavigate) resetSession(null,emptyList(),null)}
    /** Scrolling changes the toolbar owner without issuing another scroll request. */
    fun activatePage(id:String) {select(id,false)}
    /** Deliberate sidebar navigation remains available with pending or failed saves. */
    fun selectPage(id:String) {select(id,true)}
    private fun select(id:String,navigate:Boolean) {
        if(state.value.pages.none {it.id==id && !it.trashed}) return
        publish {it.copy(pageId=id,navigationSequence=it.navigationSequence+if(navigate) 1 else 0)}
        requestPage(id)
    }
    /** The host supplies visible pages and its bounded neighbor set; never loads the whole book. */
    fun visiblePages(ids:List<String>) {
        val valid=state.value.pages.filterNot {it.trashed}.map {it.id}.toSet()
        visibleIds=ids.distinct().filter {it in valid}
        loadRequests.retainAll((visibleIds+listOfNotNull(state.value.pageId)+awaitedPages).toSet())
        evictScenes()
        visibleIds.forEach {requestPage(it)}
    }
    fun retryPage(id:String) {
        if(recoveryCaptured || state.value.pages.none {it.id==id && !it.trashed}) return
        publish {s->s.copy(scenes=s.scenes+(id to (s.scenes[id] ?: PageScene(id,sequence=pageSequences[id] ?: 0)).copy(loadError=null)))}
        requestPage(id)
    }
    fun addPage()=action {
        val current=state.value;val id=requireNotNull(current.notebookId)
        val selected=current.pages.firstOrNull {it.id==current.pageId}
        val paper=selected?.takeIf {it.pdfAssetId==null}?.paper ?: Paper.BLANK
        val page=repo.addPage(id,paper)
        load(id,repo.pages(id),page.id,navigate=true)
    }
    fun setPaper(paper:Paper)=action {
        val book=requireNotNull(state.value.notebookId);val page=requireNotNull(state.value.pageId)
        repo.paper(page,paper);load(book,repo.pages(book),page)
    }
    fun trashPage(id:String,trashed:Boolean)=action {
        repo.trashPage(id,trashed);val book=requireNotNull(state.value.notebookId);val pages=repo.pages(book)
        val selected=state.value.pageId?.takeIf {p->pages.any {it.id==p && !it.trashed}} ?: pages.first {!it.trashed}.id
        load(book,pages,selected,navigate=selected!=state.value.pageId)
    }
    fun trashNotebook(id:String,trashed:Boolean)=action {repo.trashNotebook(id,trashed);if(state.value.notebookId==id && trashed) resetSession(null,emptyList(),null)}
    fun canDrawOn(id:String):Boolean {
        val s=state.value;val scene=s.scenes[id]
        return !s.busy && !s.error && !recoveryCaptured && queue.size<MAX_PENDING && queuedPoints()<MAX_RETAINED_POINTS && queuedBytes()<MAX_EDIT_BYTES &&
            s.pages.any {it.id==id && !it.trashed} && scene?.ready==true && !scene.loading && scene.loadError==null
    }
    fun addStroke(stroke:Stroke):RenderReceipt?=edit(StrokeEdit(added=normalizeStroke(stroke)))
    fun edit(edit:StrokeEdit):RenderReceipt?=state.value.pageId?.let {editPage(it,edit)}
    fun editPage(pageId:String,edit:StrokeEdit):RenderReceipt?=submit(pageId,edit,true)?.also {requestPage(pageId)}
    fun erase(strokes:List<Stroke>) {if(strokes.isNotEmpty()) edit(StrokeEdit(removed=strokes))}
    fun undo() {
        val id=state.value.pageId ?: return;val h=histories[id] ?: return;val entry=h.undo.lastOrNull() ?: return
        if(submit(id,entry.edit.inverse(),false)!=null) {h.undo.removeLast();h.redo.addLast(entry);publish {it};requestPage(id)}
    }
    fun redo() {
        val id=state.value.pageId ?: return;val h=histories[id] ?: return;val entry=h.redo.lastOrNull() ?: return
        if(submit(id,entry.edit.copy(id=newId()),false)!=null) {h.redo.removeLast();h.undo.addLast(entry);publish {it};requestPage(id)}
    }
    private fun submit(pageId:String,edit:StrokeEdit,record:Boolean,allowBusy:Boolean=false):RenderReceipt? {
        if(allowBusy) {
            val s=state.value;val scene=s.scenes[pageId]
            if(s.error || recoveryCaptured || queue.size>=MAX_PENDING || scene?.ready!=true || scene.loading || scene.loadError!=null || s.pages.none {it.id==pageId && !it.trashed}) return null
        } else if(!canDrawOn(pageId)) return null
        if(edit.added.isEmpty() && edit.removed.isEmpty() && edit.addedElements.isEmpty() && edit.removedElements.isEmpty()) return null
        val normalized=edit.copy(added=edit.added.flatMap {normalizeStroke(it)})
        if(queuedPoints()+points(normalized)>MAX_RETAINED_POINTS || queuedBytes()+payload(normalized)>MAX_EDIT_BYTES) {
            publish {it.copy(message="Save queue memory limit reached / 保存队列已达内存上限")};return null
        }
        if(record) {
            val h=histories.getOrPut(pageId) {PageHistory()};h.redo.clear();h.undo.addLast(HistoryEntry(++historyOrdinal,normalized));trimHistory()
        }
        queue.addLast(Pending(pageId,normalized))
        val scene=requireNotNull(state.value.scenes[pageId]);val sequence=scene.sequence+1
        pageSequences[pageId]=sequence
        pageVersions[pageId]=(pageVersions[pageId] ?: 0)+1
        publish {it.copy(scenes=it.scenes+(pageId to scene.copy(strokes=normalized.applyTo(scene.strokes),elements=normalized.applyElements(scene.elements),sequence=sequence)),pending=queue.size)}
        drain();return RenderReceipt(sequence,normalized,pageId,state.value.documentGeneration)
    }
    private fun points(edit:StrokeEdit)=(edit.added+edit.removed).sumOf {it.points.size.toLong()}
    private fun payload(edit:StrokeEdit)=points(edit)*40+(edit.addedElements+edit.removedElements).sumOf {it.text.length.toLong()*2+256}+(edit.added.size+edit.removed.size)*256L
    private fun queuedPoints()=queue.sumOf {points(it.edit)}
    private fun queuedBytes()=queue.sumOf {payload(it.edit)}
    private fun trimHistory() {
        while(true) {
            val entries=histories.values.flatMap {it.undo+it.redo}
            if(entries.size<=80 && entries.sumOf {points(it.edit)}<=MAX_RETAINED_POINTS && entries.sumOf {payload(it.edit)}<=MAX_EDIT_BYTES) return
            val oldest=entries.minByOrNull {it.ordinal} ?: return
            histories.values.forEach {h->h.undo.removeAll {it.ordinal==oldest.ordinal};h.redo.removeAll {it.ordinal==oldest.ordinal}}
        }
    }
    private fun drain() {
        if(writing || recoveryCaptured || queue.isEmpty()) return;writing=true
        scope.launch {
            try {while(queue.isNotEmpty()) {
                val item=queue.first();beforeSave?.invoke(item.pageId,item.edit)
                withContext(Dispatchers.IO) {repo.apply(item.pageId,item.edit)}
                queue.removeFirst();publish {it.copy(pending=queue.size,error=false)};evictScenes()
            }} catch(e:CancellationException) {throw e}
            catch(e:Exception) {publish {it.copy(error=true,message="Save failed / 保存失败: ${reason(e)}")}}
            finally {writing=false}
        }
    }
    fun retry() {if(!recoveryCaptured && queue.isNotEmpty()) {publish {it.copy(error=false)};drain()}}
    fun dismissMessage() {publish {it.copy(message=null)}}
    fun cancelOperation() {operation?.cancel()}

    fun importPdfs(uris:List<Uri>,destination:String?=state.value.folderId)=action {
        val results=mutableListOf<String>();val distinct=uris.distinct();val unique=distinct.take(100)
        if(distinct.size>100) results+="Only the first 100 files will be imported; select remaining files again / 本批最多导入 100 个文件，请重新选择剩余文件"
        try {
            unique.forEachIndexed {index,uri->
                currentCoroutineContext().ensureActive()
                val name=withContext(Dispatchers.IO) {store.displayName(uri)}
                publish {it.copy(progress="${index+1}/${unique.size} · $name")}
                var asset:Asset?=null;var committed=false
                try {
                    // Assign inside IO so prompt cancellation cannot lose a published file's handle.
                    withContext(Dispatchers.IO) {asset=store.copy(uri,"application/pdf")}
                    currentCoroutineContext().ensureActive()
                    val count=withContext(Dispatchers.IO) {pdf.pageCount(requireNotNull(asset))}
                    repo.createPdf(name.substringBeforeLast('.').ifBlank {"PDF"}.take(200),destination,requireNotNull(asset),count);committed=true
                    results+="✓ $name"
                } catch(e:CancellationException) {if(!committed) asset?.let {deleteIfUnreferenced(it)};throw e}
                catch(e:Exception) {if(!committed) asset?.let {deleteIfUnreferenced(it)};results+="✗ $name: ${reason(e)}"}
            }
        } finally {publish {it.copy(message=results.joinToString("\n").ifEmpty {"Import cancelled / 已取消导入"})}}
    }
    fun addImage(uri:Uri,targetPageId:String?=state.value.pageId,targetNotebookId:String?=state.value.notebookId) {
        val generation=state.value.documentGeneration
        if(!ownsTarget(targetPageId,targetNotebookId,generation) || targetPageId==null || !canDrawOn(targetPageId)) return
        action {
            awaitedPages+=targetPageId
            var asset:Asset?=null;var registered=false;var bitmap:Bitmap?=null;var published=false
            try {
                withContext(Dispatchers.IO) {asset=store.copy(uri,"application/octet-stream")}
                currentCoroutineContext().ensureActive()
                val copied=requireNotNull(asset)
                val mime=withContext(Dispatchers.IO) {
                    val bounds=android.graphics.BitmapFactory.Options().apply {inJustDecodeBounds=true}
                    android.graphics.BitmapFactory.decodeFile(store.file(copied.id).path,bounds);bounds.outMimeType
                }
                require(mime in setOf("image/png","image/jpeg")) {"Only JPEG and PNG images are supported / 仅支持 JPEG 和 PNG 图片"}
                asset=copied.copy(mime=requireNotNull(mime))
                decodeMutex.withLock {
                    val budget=makeDecodeRoom(8L*1024*1024)
                    bitmap=decodeImage(copied.id,budget,1200)
                    bitmapBudget.setExternal("image-import",listOf(requireNotNull(bitmap)))
                    check(ownsTarget(targetPageId,targetNotebookId,generation)) {"Page is no longer available"}
                    withContext(NonCancellable) {repo.registerAsset(requireNotNull(asset));registered=true}
                    currentCoroutineContext().ensureActive()
                    val image=requireNotNull(bitmap);val w=600f;val h=(w*image.height/image.width).coerceAtMost(900f);val actualW=h*image.width/image.height
                    val receipt=submit(targetPageId,StrokeEdit(addedElements=listOf(PageElement(kind=ElementKind.IMAGE,x=(PAGE_WIDTH-actualW)/2,y=150f,width=actualW,height=h,assetId=copied.id))),true,allowBusy=true)
                    check(receipt!=null) {"Image could not be queued / 图片未能加入保存队列"}
                    publish {s->val scene=requireNotNull(s.scenes[targetPageId]);s.copy(scenes=s.scenes+(targetPageId to scene.copy(images=scene.images+(copied.id to image),resourceVersion=scene.resourceVersion+1)))}
                    published=true
                }
            } finally {
                bitmapBudget.clearExternal("image-import")
                if(!published) bitmap?.recycle()
                // Registered assets may already be referenced by an accepted queued command.
                if(!registered) asset?.let {store.deleteUnreferenced(it)}
                awaitedPages-=targetPageId
                evictScenes()
            }
        }
    }
    private fun ownsTarget(page:String?,book:String?,generation:Long)=book!=null && state.value.notebookId==book && state.value.documentGeneration==generation && state.value.pages.any {it.id==page && !it.trashed}
    fun setText(text:String,existing:PageElement?=null,color:Int=0xff232f42.toInt(),size:Float=28f,targetPageId:String?=state.value.pageId,targetNotebookId:String?=state.value.notebookId) {
        if(!ownsTarget(targetPageId,targetNotebookId,state.value.documentGeneration) || targetPageId==null) return
        if(existing!=null && state.value.scenes[targetPageId]?.elements?.none {it.id==existing.id}!=false) return
        val e=existing?.copy(text=text,fontSize=size,color=color) ?: PageElement(kind=ElementKind.TEXT,x=100f,y=150f,width=650f,height=400f,text=text,fontSize=size,color=color)
        editPage(targetPageId,StrokeEdit(addedElements=listOf(e),removedElements=listOfNotNull(existing)))
    }
    private fun transferHooks(context:kotlin.coroutines.CoroutineContext):NotebookArchive.TransferHooks {
        var last=0L
        return NotebookArchive.TransferHooks(
            checkCancelled={context.ensureActive()},
            onProgress={done,total->
                val now=android.os.SystemClock.elapsedRealtime()
                if(now-last>=150 || done==total) {
                    last=now
                    scope.launch {if(context.isActive) publish {it.copy(progress="${done/1024/1024} / ${total/1024/1024} MiB")}}
                }
            },
            checkAvailableSpace={remaining->val free=getApplication<Application>().filesDir.usableSpace;if(free>0 && (remaining>free || free-remaining<1024*1024)) throw IOException("Not enough storage for backup / 备份空间不足")}
        )
    }
    fun export(uri:Uri)=action {
        val snapshot=repo.snapshot(requireNotNull(state.value.notebookId))
        writeDocument(uri) {out->NotebookArchive.write(snapshot,out,transferHooks(currentCoroutineContext())) {id->store.file(id).inputStream()}}
        publish {it.copy(message="backup_ok")}
    }
    fun import(uri:Uri)=action {
        val assets=mutableListOf<Asset>()
        try {
            val archive=withContext(Dispatchers.IO) {
                val parent=currentCoroutineContext()
                getApplication<Application>().contentResolver.openInputStream(uri).use {input->
                    NotebookArchive.read(requireNotNull(input),transferHooks(parent)) {metadata,stream->
                        runBlocking(parent) {store.publish(stream,metadata.mime,knownBytes=metadata.bytes).also {assets+=it}}
                    }
                }
            }
            decodeMutex.withLock {
                for(a in archive.assets) {
                    currentCoroutineContext().ensureActive()
                    if(a.mime=="application/pdf") {
                        val count=withContext(Dispatchers.IO) {pdf.pageCount(a)}
                        require(archive.pages.filter {it.page.pdfAssetId==a.id}.all {it.page.pdfPageIndex in 0 until count})
                    } else decodeImage(a.id,makeDecodeRoom(8L*1024*1024),1200).recycle()
                }
            }
            val id=repo.restore(archive,state.value.folderId).also {assets.clear()}
            val pages=repo.pages(id);load(id,pages,pages.first().id)
            publish {it.copy(message="import_ok")}
        } finally {assets.forEach {deleteIfUnreferenced(it)}}
    }
    fun exportPdf(uri:Uri)=action {
        val snapshot=repo.snapshot(requireNotNull(state.value.notebookId))
        try {decodeMutex.withLock {
            dropResources(emptySet())
            bitmapBudget.trimCaches()
            writeDocument(uri) {out->
                val document=PdfDocument()
                try {
                    snapshot.pages.forEachIndexed {index,entry->
                        currentCoroutineContext().ensureActive();publishOnMain {it.copy(progress="${index+1}/${snapshot.pages.size}")}
                        var background:Bitmap?=null;val images=linkedMapOf<String,Bitmap>()
                        try {
                            val available=bitmapBudget.availableBytes()
                            val bgLongSide=when {
                                available>=12L*1024*1024 -> 1800
                                available>=6L*1024*1024 -> 1200
                                available>=2L*1024*1024 -> 800
                                else -> 400
                            }
                            background=pdf.render(entry.page,bgLongSide)
                            val bgBytes=background?.allocationByteCount?.toLong() ?: 0L
                            val remaining=bitmapBudget.availableBytes()-bgBytes
                            val ids=entry.elements.mapNotNull {it.assetId}.distinct()
                            ids.forEachIndexed {i,id->
                                currentCoroutineContext().ensureActive()
                                val perImage=if(ids.size>0) (remaining-images.values.sumOf {it.allocationByteCount.toLong()}).coerceAtLeast(0L)/(ids.size-i) else 0L
                                val imgLongSide=when {
                                    perImage>=4L*1024*1024 -> 1600
                                    perImage>=1L*1024*1024 -> 1000
                                    perImage>=256*1024 -> 600
                                    else -> 300
                                }
                                images[id]=decodeImageOnIo(id,perImage.coerceAtLeast(8L),imgLongSide)
                            }
                            val page=document.startPage(PdfDocument.PageInfo.Builder(1000,1414,index+1).create())
                            PageContentRenderer.draw(page.canvas,entry.page.paper,entry.strokes,entry.elements,background,images)
                            document.finishPage(page)
                        } finally {background?.recycle();images.values.forEach {it.recycle()}}
                        bitmapBudget.trimCaches()
                    }
                    currentCoroutineContext().ensureActive();document.writeTo(out)
                } finally {document.close()}
            }
        }} finally {(visibleIds+listOfNotNull(state.value.pageId)).distinct().forEach {requestPage(it)}}
        publish {it.copy(message="PDF exported (flattened) / PDF 已导出（扁平化）")}
    }
    private suspend fun publishOnMain(change:(EditorState)->EditorState)=withContext(Dispatchers.Main.immediate) {publish(change)}
    fun recoveryExport(uri:Uri) {
        if(recoveryCaptured || !state.value.error || state.value.notebookId==null) return
        recoveryCaptured=true
        val current=state.value;val dirty=queue.map {it.pageId}.toSet();val overlays=current.scenes.filterKeys {it in dirty}
        scope.launch {
            try {
                val snapshot=repo.snapshot(requireNotNull(current.notebookId))
                val recoveryPages=snapshot.pages.map {entry->overlays[entry.page.id]?.let {entry.copy(strokes=it.strokes,elements=it.elements)} ?: entry}
                val extraIds=recoveryPages.flatMap {it.elements.mapNotNull {e->e.assetId}}.toSet()-snapshot.assets.map {it.id}.toSet()
                val extra=extraIds.map {requireNotNull(db.notes().asset(it)).model()}
                val recovery=snapshot.copy(pages=recoveryPages,assets=snapshot.assets+extra)
                writeDocument(uri) {out->NotebookArchive.write(recovery,out,transferHooks(currentCoroutineContext())) {id->store.file(id).inputStream()}}
                publish {it.copy(message="backup_ok")}
            } catch(e:CancellationException) {throw e}
            catch(e:Exception) {publish {it.copy(message="Operation failed / 操作失败: ${reason(e)}")}}
            finally {recoveryCaptured=false}
        }
    }
    private suspend fun writeDocument(uri:Uri,write:suspend (OutputStream)->Unit)=withContext(Dispatchers.IO) {
        val temp=File.createTempFile("export-",".tmp",getApplication<Application>().cacheDir)
        try {
            FileOutputStream(temp).use {out->
                val nonClosing=object:FilterOutputStream(out) {override fun close() {flush()}}
                write(nonClosing);out.flush();out.fd.sync()
            };currentCoroutineContext().ensureActive()
            getApplication<Application>().contentResolver.openOutputStream(uri,"wt").use {out->requireNotNull(out);temp.inputStream().use {input->val b=ByteArray(65536);while(true) {currentCoroutineContext().ensureActive();val n=input.read(b);if(n<0) break;out.write(b,0,n)}}}
        } catch(e:Exception) {try {android.provider.DocumentsContract.deleteDocument(getApplication<Application>().contentResolver,uri)} catch(_:Exception) {};throw e} finally {temp.delete()}
    }

    private fun resetSession(id:String?,pages:List<NotePage>,pageId:String?) {
        renderJob?.cancel();renderJob=null;visibleIds=emptyList();loadRequests.clear();awaitedPages.clear();histories.clear();pageVersions.clear();pageSequences.clear();resourceVersions.clear()
        publish {it.copy(notebookId=id,pages=pages,pageId=pageId,scenes=emptyMap(),documentGeneration=it.documentGeneration+1)}
        tiles.request(state.value.documentGeneration,pages,emptyList())
    }
    private suspend fun load(id:String,pages:List<NotePage>,pageId:String,navigate:Boolean=false) {
        require(pages.any {it.id==pageId && !it.trashed})
        if(state.value.notebookId!=id) resetSession(id,pages,pageId)
        else {
            val valid=pages.filterNot {it.trashed}.map {it.id}.toSet()
            val oldPages=state.value.pages.associateBy {it.id}
            val invalidated=pages.filter {p->oldPages[p.id]?.let {it.pdfAssetId!=p.pdfAssetId || it.pdfPageIndex!=p.pdfPageIndex}==true}.map {it.id}.toSet()
            invalidated.forEach {pageVersions[it]=(pageVersions[it] ?: 0)+1}
            histories.keys.retainAll(valid);pageSequences.keys.retainAll(valid);pageVersions.keys.retainAll(valid);resourceVersions.keys.retainAll(valid);loadRequests.retainAll(valid);visibleIds=visibleIds.filter {it in valid}
            publish {s->s.copy(pages=pages,pageId=pageId,navigationSequence=s.navigationSequence+if(navigate) 1 else 0,scenes=s.scenes.filterKeys {it in valid}.mapValues {(key,scene)->if(key in invalidated) scene.copy(background=null,images=emptyMap(),resourceVersion=scene.resourceVersion+1) else scene})}
        }
        awaitedPages+=pageId
        try {
            requestPage(pageId)
            // Scrolling during a structural operation must not evict the page it is awaiting.
            state.first {it.notebookId!=id || it.scenes[pageId]?.let {s->(s.ready && !s.loading && !needsLoad(pageId)) || s.loadError!=null}==true}
            state.value.scenes[pageId]?.loadError?.let {error(it)}
        } finally {awaitedPages-=pageId}
    }
    private fun needsLoad(id:String):Boolean {
        val s=state.value;val page=s.pages.firstOrNull {it.id==id && !it.trashed} ?: return false
        val scene=s.scenes[id] ?: return true
        if(scene.loading || scene.loadError!=null) return false
        return !scene.ready || (page.pdfAssetId!=null && scene.background==null) || scene.elements.mapNotNull {it.assetId}.any {it !in scene.images}
    }
    private fun requestPage(id:String) {
        if(!needsLoad(id)) return
        loadRequests+=id
        if(renderJob?.isActive==true) return
        val job=scope.launch(start=CoroutineStart.LAZY) {
            try {
                while(loadRequests.isNotEmpty()) {
                    val next=loadRequests.first();loadRequests.remove(next)
                    if(needsLoad(next)) loadScene(next)
                }
            } finally {if(renderJob===currentCoroutineContext()[Job]) renderJob=null}
        }
        renderJob=job;job.start()
    }
    private suspend fun loadScene(id:String) {
        val generation=state.value.documentGeneration
        val page=state.value.pages.firstOrNull {it.id==id && !it.trashed} ?: return
        val version=pageVersions[id] ?: 0
        publish {s->s.copy(scenes=s.scenes+(id to (s.scenes[id] ?: PageScene(id,sequence=pageSequences[id] ?: 0)).copy(loading=true,loadError=null)))}
        val unpublished=mutableListOf<Bitmap>()
        fun valid()=state.value.documentGeneration==generation && state.value.pages.any {it.id==id && !it.trashed} && (pageVersions[id] ?: 0)==version
        fun wanted()=id in visibleIds || id==state.value.pageId || id in awaitedPages
        try {
            var scene=requireNotNull(state.value.scenes[id])
            if(!scene.ready) {
                val vectors=withContext(Dispatchers.IO) {repo.strokes(id) to repo.elements(id)}
                if(!valid()) return
                publish {s->val latest=requireNotNull(s.scenes[id]);s.copy(scenes=s.scenes+(id to latest.copy(strokes=vectors.first,elements=vectors.second)))}
            }
            decodeMutex.withLock {
                if(!valid()) return@withLock
                if(!wanted()) {
                    publish {s->s.copy(scenes=s.scenes+(id to requireNotNull(s.scenes[id]).copy(ready=true,loading=false)))}
                    return@withLock
                }
                scene=requireNotNull(state.value.scenes[id])
                var background=scene.background
                if(page.pdfAssetId!=null && background==null) {
                    require(makeDecodeRoom(6L*1024*1024,id)>=6L*1024*1024) {"Page exceeds decoded image budget"}
                    background=decodeBackground(page,1200)?.also {unpublished+=it;bitmapBudget.setExternal("scene-inflight",unpublished)}
                }
                val images=linkedMapOf<String,Bitmap>()
                val ids=scene.elements.mapNotNull {it.assetId}.distinct()
                ids.forEachIndexed {index,assetId->
                    currentCoroutineContext().ensureActive()
                    val existing=state.value.scenes[id]?.images?.get(assetId)
                    if(existing==null) {
                        val available=makeDecodeRoom(2L*1024*1024,id)
                        val allowance=available/(ids.size-index).coerceAtLeast(1)
                        images[assetId]=decodeImage(assetId,allowance,1200).also {unpublished+=it;bitmapBudget.setExternal("scene-inflight",unpublished)}
                    }
                }
                if(!valid()) return@withLock
                publish {s->
                    val latest=requireNotNull(s.scenes[id])
                    s.copy(scenes=s.scenes+(id to latest.copy(background=background,images=images+latest.images,ready=true,loading=false,loadError=null,resourceVersion=latest.resourceVersion+1)))
                }
                unpublished.clear()
            }
        } catch(e:CancellationException) {throw e}
        catch(e:Exception) {if(valid()) publish {s->val scene=s.scenes[id] ?: PageScene(id);s.copy(scenes=s.scenes+(id to scene.copy(loading=false,loadError=reason(e))),message="Page load failed / 页面加载失败: ${reason(e)}")}}
        finally {
            bitmapBudget.clearExternal("scene-inflight")
            unpublished.forEach {it.recycle()}
            if(state.value.documentGeneration==generation && state.value.scenes[id]?.loading==true) publish {s->s.copy(scenes=s.scenes+(id to requireNotNull(s.scenes[id]).copy(loading=false)))}
            if(state.value.documentGeneration==generation) evictScenes()
        }
    }
    private fun evictScenes() {
        val keep=(visibleIds+listOfNotNull(state.value.pageId)+awaitedPages).toSet()
        val dirty=queue.map {it.pageId}.toSet()
        publish {s->s.copy(scenes=s.scenes.filter {(id,scene)->id in keep || id in dirty || scene.loading}.mapValues {(id,scene)->
            if(id !in keep && (scene.background!=null || scene.images.isNotEmpty())) scene.copy(background=null,images=emptyMap(),resourceVersion=scene.resourceVersion+1) else scene
        })}
    }
    private fun cachedBytes():Long {
        val seen=java.util.IdentityHashMap<Bitmap,Boolean>()
        state.value.scenes.values.forEach {s->s.background?.let {seen[it]=true};s.images.values.forEach {seen[it]=true}}
        return seen.keys.sumOf {it.allocationByteCount.toLong()}
    }
    private fun dropResources(keep:Set<String>) {
        publish {s->s.copy(scenes=s.scenes.mapValues {(id,scene)->
            if(id !in keep && (scene.background!=null || scene.images.isNotEmpty())) scene.copy(background=null,images=emptyMap(),resourceVersion=scene.resourceVersion+1) else scene
        })}
    }
    /** Called on Main under decodeMutex; includes room for EXIF's second bitmap. */
    private fun makeDecodeRoom(wanted:Long,protected:String?=null):Long {
        evictScenes()
        if(DECODED_BYTES-cachedBytes()<wanted) {
            val candidates=state.value.scenes.keys.sortedBy {if(it in visibleIds) 1 else 0}
            for(id in candidates) {
                if(id==protected) continue
                val keep=state.value.scenes.keys-id;dropResources(keep)
                if(DECODED_BYTES-cachedBytes()>=wanted) break
            }
        }
        if(bitmapBudget.availableBytes()<wanted) bitmapBudget.trimCaches()
        return minOf(DECODED_BYTES-cachedBytes(),bitmapBudget.availableBytes())
    }
    private suspend fun decodeBackground(page:NotePage,side:Int):Bitmap? {
        val pixels=side.coerceIn(512,2048)
        val bytes=(PAGE_WIDTH*pixels/PAGE_HEIGHT).toInt().toLong()*pixels*4
        val reservation=requireNotNull(bitmapBudget.reserve(bytes)) {"PDF background budget unavailable"}
        var result:Bitmap?=null
        try {withContext(Dispatchers.IO) {result=pdf.render(page,side)};return result}
        catch(e:Exception) {result?.recycle();throw e}
        finally {reservation.close()}
    }
    private suspend fun decodeImage(id:String,budget:Long,side:Int):Bitmap {
        val allowance=minOf(budget,bitmapBudget.availableBytes())
        require(allowance>=8) {"Image budget unavailable"}
        val reservation=requireNotNull(bitmapBudget.reserve(allowance)) {"Image budget unavailable"}
        var result:Bitmap?=null
        try {withContext(Dispatchers.IO) {result=decodeImageOnIo(id,allowance,side)};return requireNotNull(result)}
        catch(e:Exception) {result?.recycle();throw e}
        finally {reservation.close()}
    }
    private fun decodeImageOnIo(id:String,budget:Long,side:Int):Bitmap {
        require(budget>=8) {"Page exceeds decoded image budget / 页面图片超出内存预算"}
        val maxSide=sqrt(budget.toDouble()/8).toInt().coerceIn(1,side)
        return pdf.image(id,maxSide).also {if(it.allocationByteCount.toLong()*2>budget) {it.recycle();error("Image exceeds decoded image budget")}}
    }
    private fun action(block:suspend ()->Unit) {
        if(!state.value.canNavigate || recoveryCaptured) return
        publish {it.copy(busy=true)}
        val job=scope.launch(start=CoroutineStart.LAZY) {
            try {block()}
            catch(e:CancellationException) {publish {it.copy(message=it.message ?: "Cancelled / 已取消")};throw e}
            catch(e:Exception) {publish {it.copy(message="Operation failed / 操作失败: ${reason(e)}")}}
            finally {publish {it.copy(busy=false,progress=null)};operation=null}
        }
        operation=job;job.start()
    }
    private suspend fun deleteIfUnreferenced(asset:Asset)=withContext(NonCancellable+Dispatchers.IO) {
        // A cancellation may arrive just after Room commits. Never delete a published reference.
        if(db.notes().assetReferences(asset.id)==0) store.deleteUnreferenced(asset)
    }
    private fun reason(e:Exception)=when(e) {is SecurityException->"No permission or encrypted PDF / 权限不足或 PDF 已加密";is IOException->"Cannot read/write file / 文件读写失败";else->e.message?.take(160) ?: "Unsupported content / 内容不受支持"}
    override fun onCleared() {
        previews.close();tiles.close();pdfSubscriber=null;bitmapBudget.clearExternal("editor-scenes")
        scope.cancel()
        // Room must not close underneath a cancelled transaction or a NonCancellable commit.
        CoroutineScope(Dispatchers.IO).launch {supervisor.join();db.close()}
        super.onCleared()
    }
}
