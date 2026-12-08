package org.papernative.notes.pdf
import android.content.Context
import android.graphics.*
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.ensureActive
import org.papernative.model.*
import org.papernative.notes.data.*
import org.papernative.notes.render.PageContentRenderer
import org.papernative.document.PdfTileGeometry
import java.io.*
import kotlin.coroutines.coroutineContext
import kotlin.math.*

class PdfService(private val context:Context,private val store:AttachmentStore) {
    fun pageCount(asset:Asset):Int=ParcelFileDescriptor.open(store.file(asset.id),ParcelFileDescriptor.MODE_READ_ONLY).use {fd->PdfRenderer(fd).use {renderer->
        require(renderer.pageCount in 1..2000) {"PDF page count unsupported"}
        // Other pages are validated lazily; do not scan a large document before opening it.
        renderer.openPage(0).use {require(it.width>0 && it.height>0) {"Invalid PDF dimensions"}}
        renderer.pageCount
    }}
    fun render(page:NotePage,longSide:Int=1600):Bitmap? {
        val id=page.pdfAssetId ?: return null
        return ParcelFileDescriptor.open(store.file(id),ParcelFileDescriptor.MODE_READ_ONLY).use {fd->PdfRenderer(fd).use {renderer->
            renderer.openPage(page.pdfPageIndex).use {pdf->
                val mapping=org.papernative.document.PdfPageMapping.fit(pdf.width,pdf.height)
                val factor=mapping.width/pdf.width
                val width=mapping.width;val height=mapping.height
                val scale=longSide.coerceIn(512,2048)/PAGE_HEIGHT
                val bitmap=Bitmap.createBitmap((PAGE_WIDTH*scale).toInt().coerceAtLeast(1),(PAGE_HEIGHT*scale).toInt().coerceAtLeast(1),Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.WHITE)
                val matrix=Matrix().apply {setScale(factor*scale,factor*scale);postTranslate((PAGE_WIDTH-width)*scale/2,(PAGE_HEIGHT-height)*scale/2)}
                try {pdf.render(bitmap,null,matrix,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);bitmap}
                catch(e:Throwable) {bitmap.recycle();throw e}
            }
        }}
    }
    /** Worker-owned, one renderer reused across tiles; never shared across concurrent callers. */
    inner class TileSession(assetId:String):Closeable {
        private val fd=ParcelFileDescriptor.open(store.file(assetId),ParcelFileDescriptor.MODE_READ_ONLY)
        private val renderer=try {PdfRenderer(fd)} catch(e:Throwable) {fd.close();throw e}
        fun render(pageIndex:Int,tile:PdfTileGeometry.Tile):Bitmap=renderer.openPage(pageIndex).use {page->
            val mapping=org.papernative.document.PdfPageMapping.fit(page.width,page.height)
            val ratio=tile.rasterScale
            val bitmap=Bitmap.createBitmap(tile.pixelWidth,tile.pixelHeight,Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(Color.WHITE)
                val matrix=Matrix().apply {
                    setScale(mapping.width/page.width*ratio,mapping.height/page.height*ratio)
                    postTranslate(mapping.left*ratio-tile.sampleLeft,mapping.top*ratio-tile.sampleTop)
                }
                page.render(bitmap,null,matrix,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bitmap
            } catch(e:Throwable) {bitmap.recycle();throw e}
        }
        override fun close() {try {renderer.close()} finally {fd.close()}}
    }
    fun tileSession(assetId:String)=TileSession(assetId)
    fun image(id:String,maxSide:Int=1600):Bitmap {
        val file=store.file(id)
        val bounds=BitmapFactory.Options().apply {inJustDecodeBounds=true};BitmapFactory.decodeFile(file.path,bounds)
        require(bounds.outWidth>0 && bounds.outHeight>0 && bounds.outWidth.toLong()*bounds.outHeight<=100_000_000) {"Image too large or unsupported"}
        var sample=1;while(max(bounds.outWidth,bounds.outHeight)/sample>maxSide) sample*=2
        val decoded=requireNotNull(BitmapFactory.decodeFile(file.path,BitmapFactory.Options().apply {inSampleSize=sample}))
        // JPEG EXIF is handled by android.media.ExifInterface, without importing third-party code.
        val orientation=try {android.media.ExifInterface(file.path).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION,1)} catch(_:IOException) {1}
        val matrix=Matrix()
        when(orientation) {2->matrix.setScale(-1f,1f);3->matrix.setRotate(180f);4->matrix.setScale(1f,-1f);5->{matrix.setRotate(90f);matrix.postScale(-1f,1f)};6->matrix.setRotate(90f);7->{matrix.setRotate(270f);matrix.postScale(-1f,1f)};8->matrix.setRotate(270f)}
        return if(orientation in 2..8) Bitmap.createBitmap(decoded,0,0,decoded.width,decoded.height,matrix,true).also {if(it!==decoded) decoded.recycle()} else decoded
    }
    /** Share a pixel budget across the visible page; many images must not each decode at 1600px. */
    fun images(ids:List<String>):Map<String,Bitmap> {
        val unique=ids.distinct();if(unique.isEmpty()) return emptyMap()
        val side=sqrt(8_000_000.0/unique.size).toInt().coerceIn(1,1600)
        val decoded=linkedMapOf<String,Bitmap>()
        try {unique.forEach {decoded[it]=image(it,side)};return decoded}
        catch(e:Exception) {decoded.values.forEach {it.recycle()};throw e}
    }
    suspend fun export(archive:ArchivedNotebook,output:OutputStream,progress:(Int,Int)->Unit) {
        val document=PdfDocument()
        try {
            archive.pages.forEachIndexed {index,entry->
                coroutineContext.ensureActive();progress(index+1,archive.pages.size)
                val background=render(entry.page,1800)
                var images:Map<String,Bitmap> = emptyMap()
                try {
                    images=this.images(entry.elements.mapNotNull {it.assetId})
                    val page=document.startPage(PdfDocument.PageInfo.Builder(1000,1414,index+1).create())
                    PageContentRenderer.draw(page.canvas,entry.page.paper,entry.strokes,entry.elements,background,images)
                    document.finishPage(page)
                } finally {background?.recycle();images.values.forEach {it.recycle()}}
            }
            coroutineContext.ensureActive();document.writeTo(output)
        } finally {document.close()}
    }
}
