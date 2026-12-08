package org.papernative.notes.data
import androidx.room.withTransaction
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.papernative.document.*
import org.papernative.model.*

data class PageRevision(val page:NotePage,val pdfSha256:String?)
data class NotebookSummary(val notebook:Notebook,val pageCount:Int,val firstPage:PageRevision?)
data class PageSnapshot(val page:NotePage,val strokes:List<Stroke>,val elements:List<PageElement>,val assets:List<Asset>)

class NoteRepository(private val db:NotesDatabase) {
    private val dao=db.notes()
    val notebooks=dao.observeNotebooks().map {rows->rows.map {it.model()}}
    val folders=dao.observeFolders().map {rows->rows.map {it.model()}}
    val librarySummaries=dao.observeLibrarySummaries().map {rows->rows.map {row->NotebookSummary(row.notebook.model(),row.pageCount,row.firstPage?.let {PageRevision(it.model(),row.pdfSha256)})}}
    fun observePageRevisions(notebookId:String)=dao.observePageRevisions(notebookId).map {rows->rows.map {PageRevision(it.page.model(),it.pdfSha256)}}
    fun observePageRevision(notebookId:String,pageId:String)=dao.observePageRevision(notebookId,pageId).map {row->row?.let {PageRevision(it.page.model(),it.pdfSha256)}}
    /** A consistent single-page read. Never loads any sibling's strokes or elements. */
    suspend fun pageSnapshot(notebookId:String,pageId:String):PageSnapshot?=db.withTransaction {
        if(dao.notebook(notebookId)?.trashed!=false) return@withTransaction null
        val page=dao.page(pageId)?.takeIf {it.notebookId==notebookId && !it.trashed} ?: return@withTransaction null
        val elements=elements(pageId)
        val assetIds=(listOfNotNull(page.pdfAssetId)+elements.mapNotNull {it.assetId}).toSet()
        PageSnapshot(page.model(),strokes(pageId),elements,assetIds.map {requireNotNull(dao.asset(it)).model()})
    }
    private suspend fun validFolder(id:String?) {if(id!=null) require(dao.folders().any {it.id==id && !it.trashed}) {"Folder unavailable"}}
    suspend fun create(title:String,folder:String?=null,paper:Paper=Paper.RULED):String=db.withTransaction {
        validFolder(folder);val id=newId();dao.insertNotebook(NotebookRow(id,validTitle(title),System.currentTimeMillis(),folderId=folder));dao.insertPage(PageRow(newId(),id,0,paper.name));id
    }
    suspend fun createFolder(title:String,parent:String?,colorKey:String=FolderColors.INK):String=db.withTransaction {
        require(colorKey in FolderColors.keys);validFolder(parent);val id=newId();dao.insertFolder(FolderRow(id,validTitle(title),parent,colorKey=colorKey));id
    }
    suspend fun setFolderColor(id:String,colorKey:String)=db.withTransaction {
        require(colorKey in FolderColors.keys);validFolder(id);dao.setFolderColor(id,colorKey)
    }
    suspend fun renameFolder(id:String,title:String)=dao.renameFolder(id,validTitle(title))
    suspend fun moveNotebook(id:String,folder:String?)=db.withTransaction {validFolder(folder);requireNotNull(dao.notebook(id));dao.moveNotebook(id,folder)}
    suspend fun moveFolder(id:String,parent:String?)=db.withTransaction {
        validFolder(parent);val all=dao.folders().associateBy {it.id};require(all[id]?.trashed==false)
        var cursor=parent;val visited=hashSetOf<String>()
        while(cursor!=null) {require(cursor!=id && visited.add(cursor)) {"Folder cycle"};cursor=all[cursor]?.parentId}
        dao.moveFolder(id,parent)
    }
    suspend fun trashFolder(id:String,trashed:Boolean)=db.withTransaction {
        val all=dao.folders().associateBy {it.id};val folder=requireNotNull(all[id]);val parent=folder.parentId?.takeIf {all[it]?.trashed==false}
        if(trashed) {dao.moveFolderBooks(id,parent);dao.moveFolderChildren(id,parent)} else dao.moveFolder(id,parent)
        dao.trashFolder(id,trashed)
    }
    suspend fun pages(id:String)=dao.pages(id).map {it.model()}
    suspend fun strokes(id:String)=dao.strokes(id).map {StrokeCodec.decode(it.payload)}.sortedWith(compareBy<Stroke>{it.paintOrder}.thenBy {it.groupId}.thenBy {it.segmentIndex}.thenBy {it.id})
    suspend fun elements(id:String)=dao.elements(id).map {it.model()}
    suspend fun addPage(id:String,paper:Paper):NotePage=db.withTransaction {
        require(dao.notebook(id)?.trashed==false)
        require(dao.activePageCount(id)<2000) {"Notebook page limit reached"}
        val pos=(dao.pages(id).maxOfOrNull {it.position}?:-1)+1
        val row=PageRow(newId(),id,pos,paper.name);dao.insertPage(row);dao.touch(id,System.currentTimeMillis());row.model()
    }
    suspend fun apply(pageId:String,edit:StrokeEdit)=db.withTransaction {
        if(dao.commandExists(edit.id)>0) return@withTransaction
        val page=requireNotNull(dao.page(pageId));require(!page.trashed && dao.notebook(page.notebookId)?.trashed==false)
        dao.deleteStrokes(pageId,edit.removed.map {it.id});dao.deleteElements(pageId,edit.removedElements.map {it.id})
        edit.added.forEach {dao.insertStroke(StrokeRow(it.id,pageId,it.paintOrder,StrokeCodec.encode(it)))}
        edit.addedElements.forEach {e->e.assetId?.let {requireNotNull(dao.asset(it))};dao.insertElement(ElementRow.from(pageId,e))}
        dao.bumpRevision(pageId);dao.insertCommand(CommandRow(edit.id,pageId,page.revision+1));dao.touch(page.notebookId,System.currentTimeMillis())
    }
    suspend fun registerAsset(asset:Asset)=dao.insertAsset(AssetRow(asset.id,asset.mime,asset.bytes,asset.sha256))
    suspend fun createPdf(title:String,folder:String?,asset:Asset,count:Int):String=db.withTransaction {
        require(count in 1..2000);validFolder(folder);registerAsset(asset)
        val id=newId();dao.insertNotebook(NotebookRow(id,validTitle(title),System.currentTimeMillis(),folderId=folder))
        repeat(count) {currentCoroutineContext().ensureActive();dao.insertPage(PageRow(newId(),id,it,Paper.BLANK.name,pdfAssetId=asset.id,pdfPageIndex=it))};id
    }
    suspend fun rename(id:String,title:String)=dao.rename(id,validTitle(title),System.currentTimeMillis())
    suspend fun trashNotebook(id:String,trashed:Boolean)=db.withTransaction {
        val book=requireNotNull(dao.notebook(id))
        if(!trashed && book.folderId!=null && dao.folders().none {it.id==book.folderId && !it.trashed}) dao.moveNotebook(id,null)
        dao.trashNotebook(id,trashed)
    }
    suspend fun trashPage(id:String,trashed:Boolean)=db.withTransaction {
        val page=requireNotNull(dao.page(id))
        if(trashed && !page.trashed) require(dao.activePageCount(page.notebookId)>1)
        if(!trashed && page.trashed) require(dao.activePageCount(page.notebookId)<2000) {"Notebook page limit reached"}
        dao.trashPage(id,trashed);dao.touch(page.notebookId,System.currentTimeMillis())
    }
    suspend fun paper(id:String,paper:Paper)=db.withTransaction {dao.setPaper(id,paper.name);dao.touch(requireNotNull(dao.page(id)).notebookId,System.currentTimeMillis())}
    suspend fun snapshot(id:String):ArchivedNotebook=db.withTransaction {
        val row=requireNotNull(dao.notebook(id));val pages=dao.pages(id).filterNot {it.trashed}.map {ArchivedPage(it.model(),strokes(it.id),elements(it.id))}
        val assetIds=pages.flatMap {p->listOfNotNull(p.page.pdfAssetId)+p.elements.mapNotNull {it.assetId}}.toSet()
        ArchivedNotebook(row.model(),pages,assetIds.map {requireNotNull(dao.asset(it)).model()})
    }
    suspend fun restore(archive:ArchivedNotebook,folder:String?=null):String=db.withTransaction {
        require(archive.pages.size in 1..2000) {"Notebook page count unsupported"}
        validFolder(folder);val id=newId();dao.insertNotebook(NotebookRow(id,validTitle(archive.notebook.title),System.currentTimeMillis(),folderId=folder))
        archive.assets.forEach {currentCoroutineContext().ensureActive();registerAsset(it)}
        val groups=mutableMapOf<String,String>()
        archive.pages.forEachIndexed {index,entry->
            currentCoroutineContext().ensureActive()
            val pageId=newId();dao.insertPage(PageRow(pageId,id,index,entry.page.paper.name,pdfAssetId=entry.page.pdfAssetId,pdfPageIndex=entry.page.pdfPageIndex))
            entry.strokes.forEach {s->
                currentCoroutineContext().ensureActive()
                normalizeStroke(s.copy(id=newId(),groupId=groups.getOrPut(s.groupId) {newId()})).forEach {p->
                    currentCoroutineContext().ensureActive();dao.insertStroke(StrokeRow(p.id,pageId,p.paintOrder,StrokeCodec.encode(p)))
                }
            }
            entry.elements.forEach {currentCoroutineContext().ensureActive();dao.insertElement(ElementRow.from(pageId,it.copy(id=newId())))}
        };id
    }
    private fun validTitle(title:String)=title.trim().also {require(it.isNotBlank() && it.length<=200)}
}
