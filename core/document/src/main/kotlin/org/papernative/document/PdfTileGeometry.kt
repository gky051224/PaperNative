package org.papernative.document

import org.papernative.model.PAGE_WIDTH
import org.papernative.model.PAGE_HEIGHT
import kotlin.math.*

/** A bounded raster grid in canonical page coordinates; no Android or whole-page allocation. */
object PdfTileGeometry {
    const val TILE=512
    const val BLEED=2
    data class Tile(val level:Int,val column:Int,val row:Int,val left:Int,val top:Int,val right:Int,val bottom:Int) {
        val rasterScale:Float get()=scale(level)
        val sampleLeft:Int get()=(left-BLEED).coerceAtLeast(0)
        val sampleTop:Int get()=(top-BLEED).coerceAtLeast(0)
        val sampleRight:Int get()=(right+BLEED).coerceAtMost(ceil(PAGE_WIDTH*rasterScale).toInt())
        val sampleBottom:Int get()=(bottom+BLEED).coerceAtMost(ceil(PAGE_HEIGHT*rasterScale).toInt())
        val pixelWidth:Int get()=sampleRight-sampleLeft
        val pixelHeight:Int get()=sampleBottom-sampleTop
    }
    fun scale(level:Int):Float=2.0.pow(level.coerceIn(-8,16)/2.0).toFloat()
    /** Keep the previous grid across small zoom jitter, with at most 10% undersampling.
     * The tile-count cap still wins over hysteresis for a larger visible region. */
    fun level(screenScale:Float,previousLevel:Int?=null):Int {
        require(screenScale.isFinite() && screenScale>0)
        if(previousLevel!=null && previousLevel in -8..16 &&
            screenScale>=scale(previousLevel-1)*0.9f && screenScale<=scale(previousLevel)*1.1f) return previousLevel
        return ceil(2*log2(screenScale.toDouble())).toInt().coerceIn(-8,16)
    }
    fun plan(visible:Bounds,screenScale:Float,maxTiles:Int=32,previousLevel:Int?=null):List<Tile> {
        require(maxTiles>0)
        var level=level(screenScale,previousLevel)
        while(true) {
            val tiles=atLevel(visible,level,maxTiles)
            if(tiles!=null) return tiles
            if(level<=-8) return emptyList()
            level--
        }
    }
    private fun atLevel(b:Bounds,level:Int,max:Int):List<Tile>? {
        val scale=scale(level)
        val l=b.left.coerceIn(0f,PAGE_WIDTH);val t=b.top.coerceIn(0f,PAGE_HEIGHT)
        val r=b.right.coerceIn(0f,PAGE_WIDTH);val bottom=b.bottom.coerceIn(0f,PAGE_HEIGHT)
        if(r<=l || bottom<=t) return emptyList()
        val width=ceil(PAGE_WIDTH*scale).toInt();val height=ceil(PAGE_HEIGHT*scale).toInt()
        val firstX=floor(l*scale/TILE).toInt();val firstY=floor(t*scale/TILE).toInt()
        val lastX=(ceil(r*scale/TILE).toInt()-1).coerceAtMost((width-1)/TILE)
        val lastY=(ceil(bottom*scale/TILE).toInt()-1).coerceAtMost((height-1)/TILE)
        if((lastX-firstX+1).toLong()*(lastY-firstY+1)>max) return null
        val cx=(l+r)*scale/2;val cy=(t+bottom)*scale/2
        return (firstY..lastY).flatMap {y->(firstX..lastX).map {x->Tile(level,x,y,x*TILE,y*TILE,minOf((x+1)*TILE,width),minOf((y+1)*TILE,height))}}
            .sortedBy {hypot((it.left+it.right)/2f-cx,(it.top+it.bottom)/2f-cy)}
    }
}
