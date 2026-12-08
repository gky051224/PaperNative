package org.papernative.model

import java.util.UUID
fun newId(): String = UUID.randomUUID().toString()
const val PAGE_WIDTH = 1000f
const val PAGE_HEIGHT = 1414f
const val MAX_POINTS = 100_000
enum class Paper { BLANK, RULED, GRID }
enum class Tool { PEN, HIGHLIGHTER, ERASER, LASSO }
enum class ElementKind { IMAGE, TEXT }
data class InkPoint(val x: Float,val y: Float,val pressure: Float,val timeMillis: Long,val tilt: Float=0f,val orientation: Float=0f) {
    init {
        require(listOf(x,y,pressure,tilt,orientation).all {it.isFinite()})
        require(x in -100f..(PAGE_WIDTH+100f) && y in -100f..(PAGE_HEIGHT+100f))
        require(pressure in 0f..1f && timeMillis>=0)
    }
}
data class Stroke(val id: String=newId(),val tool: Tool,val color: Int,val width: Float,val points: List<InkPoint>,val paintOrder: Long=System.currentTimeMillis(),val groupId: String=id,val segmentIndex: Int=0) {
    init {
        require(id.length in 1..100 && groupId.length in 1..100 && segmentIndex>=0)
        require(tool==Tool.PEN || tool==Tool.HIGHLIGHTER)
        require(width.isFinite() && width in 0.1f..100f)
        require(points.size in 1..MAX_POINTS)
        require(points.zipWithNext().all {(a,b)->a.timeMillis<=b.timeMillis})
    }
}
/** Stable persistence keys, deliberately independent of UI colors and localized names. */
object FolderColors {
    const val INK = "ink"
    val keys: List<String> = listOf(INK, "blue", "teal", "green", "amber", "rose", "purple")
}
data class Folder(val id: String,val title: String,val parentId: String?=null,val trashed: Boolean=false,val colorKey: String=FolderColors.INK) {
    init { require(colorKey in FolderColors.keys) { "Unknown folder color" } }
}
data class Notebook(val id: String,val title: String,val updatedAt: Long,val trashed: Boolean=false,val folderId: String?=null)
data class NotePage(val id: String,val notebookId: String,val position: Int,val paper: Paper,val revision: Long=0,val trashed: Boolean=false,val pdfAssetId: String?=null,val pdfPageIndex: Int=0)
data class PageElement(
    val id: String=newId(),val kind: ElementKind,val x: Float,val y: Float,val width: Float,val height: Float,
    val paintOrder: Long=System.currentTimeMillis(),val assetId: String?=null,val text: String="",val fontSize: Float=28f,val color: Int=0xff232f42.toInt(),
) {
    init {
        require(id.length in 1..100)
        require(listOf(x,y,width,height,fontSize).all {it.isFinite()})
        require(x>=0 && y>=0 && width>0 && height>0 && x+width<=PAGE_WIDTH+0.1f && y+height<=PAGE_HEIGHT+0.1f)
        require(fontSize in 1f..500f && text.length<=20_000)
        require(kind!=ElementKind.IMAGE || !assetId.isNullOrBlank())
    }
}
data class Asset(val id: String,val mime: String,val bytes: Long,val sha256: String)
data class ArchivedPage(val page: NotePage,val strokes: List<Stroke>,val elements: List<PageElement> = emptyList())
data class ArchivedNotebook(val notebook: Notebook,val pages: List<ArchivedPage>,val assets: List<Asset> = emptyList())
