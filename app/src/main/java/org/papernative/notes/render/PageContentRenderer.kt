package org.papernative.notes.render
import android.graphics.*
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import org.papernative.model.*

/** Single compositor for preview and PDF. Coordinates are document units. */
object PageContentRenderer {
    class Prepared(strokes:List<Stroke>,elements:List<PageElement>) {
        internal val layers:List<Pair<Long,Any>> = (strokes.groupBy {it.groupId}.values.map {it.first().paintOrder to it}+elements.map {it.paintOrder to it}).sortedBy {it.first}
        internal val text=elements.filter {it.kind==ElementKind.TEXT}.associate {it.id to textLayout(it)}
    }
    private fun textLayout(e:PageElement):StaticLayout {
        val paint=TextPaint(Paint.ANTI_ALIAS_FLAG).apply {color=e.color;textSize=e.fontSize}
        return StaticLayout.Builder.obtain(e.text,0,e.text.length,paint,e.width.toInt().coerceAtLeast(1)).setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).build()
    }
    fun draw(canvas:Canvas,paper:Paper,strokes:List<Stroke>,elements:List<PageElement>,background:Bitmap?=null,images:Map<String,Bitmap> = emptyMap(),prepared:Prepared?=null,live:Stroke?=null,pdfLayer:org.papernative.notes.pdf.PdfLayerFrame?=null) {
        canvas.save();canvas.clipRect(0f,0f,PAGE_WIDTH,PAGE_HEIGHT)
        val p=Paint(Paint.ANTI_ALIAS_FLAG);p.color=Color.rgb(255,254,249);canvas.drawRect(0f,0f,PAGE_WIDTH,PAGE_HEIGHT,p)
        if(background!=null) {p.isFilterBitmap=true;canvas.drawBitmap(background,null,RectF(0f,0f,PAGE_WIDTH,PAGE_HEIGHT),p)}
        else if(paper!=Paper.BLANK) {
            p.color=Color.rgb(219,227,235);p.strokeWidth=0.8f
            var y=48f;while(y<PAGE_HEIGHT) {canvas.drawLine(0f,y,PAGE_WIDTH,y,p);y+=32f}
            if(paper==Paper.GRID) {var x=20f;while(x<PAGE_WIDTH) {canvas.drawLine(x,0f,x,PAGE_HEIGHT,p);x+=32f}}
        }
        pdfLayer?.tiles?.forEach {image->
            val tile=image.tile;val s=tile.rasterScale
            canvas.save()
            canvas.clipRect(tile.left/s,tile.top/s,tile.right/s,tile.bottom/s)
            p.isFilterBitmap=true
            canvas.drawBitmap(image.bitmap,null,RectF(tile.sampleLeft/s,tile.sampleTop/s,tile.sampleRight/s,tile.sampleBottom/s),p)
            canvas.restore()
        }
        val scene=prepared ?: Prepared(strokes,elements)
        scene.layers.forEach {(_,item)->
            if(item is PageElement) drawElement(canvas,item,images,scene.text[item.id])
            else {
                @Suppress("UNCHECKED_CAST") val group=item as List<Stroke>
                drawStrokeGroup(canvas,group)
            }
        }
        if(live!=null) drawStrokeGroup(canvas,listOf(live))
        canvas.restore()
    }
    fun drawStrokeGroup(canvas:Canvas,group:List<Stroke>) {
        if(group.isEmpty()) return
        val first=group.first();val p=Paint(Paint.ANTI_ALIAS_FLAG).apply {color=first.color;strokeCap=Paint.Cap.ROUND;strokeJoin=Paint.Join.ROUND}
        val layer=if(first.tool==Tool.HIGHLIGHTER) canvas.saveLayerAlpha(0f,0f,PAGE_WIDTH,PAGE_HEIGHT,85) else -1
        group.sortedBy {it.segmentIndex}.forEach {stroke->
            val points=stroke.points
            if(stroke.tool==Tool.HIGHLIGHTER) {
                p.style=Paint.Style.STROKE;p.strokeWidth=stroke.width
                val path=Path();path.moveTo(points[0].x,points[0].y);for(i in 1 until points.size) path.lineTo(points[i].x,points[i].y)
                if(points.size==1) {p.style=Paint.Style.FILL;canvas.drawCircle(points[0].x,points[0].y,stroke.width/2,p)} else canvas.drawPath(path,p)
            } else {
                fun w(point:InkPoint)=stroke.width*(0.35f+0.65f*point.pressure)
                if(points.size==1) {p.style=Paint.Style.FILL;canvas.drawCircle(points[0].x,points[0].y,w(points[0])/2,p)}
                else for(i in 1 until points.size) {p.strokeWidth=(w(points[i-1])+w(points[i]))/2;canvas.drawLine(points[i-1].x,points[i-1].y,points[i].x,points[i].y,p)}
            }
        }
        if(layer>=0) canvas.restoreToCount(layer)
    }
    private fun drawElement(canvas:Canvas,e:PageElement,images:Map<String,Bitmap>,preparedText:StaticLayout?=null) {
        if(e.kind==ElementKind.IMAGE) {
            images[e.assetId]?.let {canvas.drawBitmap(it,null,RectF(e.x,e.y,e.x+e.width,e.y+e.height),Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))}
        } else {
            val layout=preparedText ?: textLayout(e)
            canvas.save();canvas.clipRect(e.x,e.y,e.x+e.width,e.y+e.height);canvas.translate(e.x,e.y);layout.draw(canvas);canvas.restore()
        }
    }
}
