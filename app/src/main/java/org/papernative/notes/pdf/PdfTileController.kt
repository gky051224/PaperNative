package org.papernative.notes.pdf

import android.graphics.Bitmap
import android.os.Looper
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import org.papernative.document.Bounds
import org.papernative.document.PdfTileGeometry
import org.papernative.model.NotePage
import org.papernative.notes.render.BitmapBudget

/** All requests, cache accounting and publication are Main confined. Native renders use the shared gate. */
data class PdfViewportRegion(val pageId:String,val visible:Bounds,val screenScale:Float)
data class PdfTileImage(val tile:PdfTileGeometry.Tile,val bitmap:Bitmap)
data class PdfLayerFrame(val assetId:String,val pageIndex:Int,val tiles:List<PdfTileImage>)
class PdfTileController(private val pdf:PdfService,private val budget:BitmapBudget,private val scope:CoroutineScope) {
    private data class Key(val asset:String,val page:Int,val tile:PdfTileGeometry.Tile)
    private val cache=LinkedHashMap<Key,BitmapBudget.Handle>(32,0.75f,true)
    private var wanted=linkedSetOf<Key>()
    private var sources=emptyMap<String,Pair<String,Int>>()
    private var levels=emptyMap<String,Int>()
    private var generation=-1L
    // Also invalidate A -> B -> A source changes within one document generation.
    private var sourceEpoch=0L
    private var requestSerial=0L
    private var worker:Job?=null
    private val failed=mutableSetOf<Key>()
    private var closed=false
    private val trimmerOwner="pdf-tiles-${System.identityHashCode(this)}"
    var onFrames:(Map<String,PdfLayerFrame>)->Unit={}
    var completedRenders=0L;private set
    init {budget.registerTrimmer(trimmerOwner) {trim()}}
    private fun checkMain() {check(Looper.myLooper()==Looper.getMainLooper()) {"PDF tiles must be accessed on Main"}}
    fun request(documentGeneration:Long,pages:List<NotePage>,regions:List<PdfViewportRegion>) {
        checkMain()
        if(closed) return
        requestSerial++
        val changedGeneration=generation!=documentGeneration
        if(changedGeneration) {
            generation=documentGeneration;wanted.clear();sources=emptyMap();levels=emptyMap();failed.clear()
            cache.values.forEach {it.release()};cache.clear()
        }
        val byId=pages.associateBy {it.id}
        val next=linkedSetOf<Key>()
        val source=linkedMapOf<String,Pair<String,Int>>()
        val nextLevels=linkedMapOf<String,Int>()
        val maxTiles=(budget.limit/(516L*516*4)/2).coerceIn(4L,24L).toInt()
        val perPage=(maxTiles/regions.size.coerceAtLeast(1)).coerceAtLeast(2)
        regions.forEach {region->
            val page=byId[region.pageId]?.takeUnless {it.trashed} ?: return@forEach
            val asset=page.pdfAssetId ?: return@forEach
            val pageSource=asset to page.pdfPageIndex
            source[page.id]=pageSource
            val previous=levels[page.id].takeIf {sources[page.id]==pageSource}
            val plan=PdfTileGeometry.plan(region.visible,region.screenScale,perPage,previous)
            plan.firstOrNull()?.let {nextLevels[page.id]=it.level}
            plan.forEach {tile->next+=Key(asset,page.pdfPageIndex,tile)}
        }
        val changedSources=source!=sources
        if(changedGeneration || changedSources) {sourceEpoch++;failed.clear()}
        val changed=changedGeneration || changedSources || next!=wanted
        wanted=next;sources=source;levels=nextLevels;failed.retainAll(next)
        if(changed) {evict();publish()}
        // Even identical demand can become admissible after base resources release their budget.
        start()
    }
    private fun evict() {
        val iterator=cache.entries.iterator()
        while(iterator.hasNext()) {
            val e=iterator.next()
            val sameSource=sources.values.any {it.first==e.key.asset && it.second==e.key.page}
            if(!sameSource || (cache.size>32 && e.key !in wanted)) {iterator.remove();e.value.release()}
        }
    }
    private fun trim() {
        checkMain()
        // Called synchronously by BitmapBudget.trimCaches on Main, never from the IO render.
        var changed=false
        val iterator=cache.entries.iterator()
        while(iterator.hasNext()) {
            val e=iterator.next()
            if(e.key !in wanted) {iterator.remove();e.value.release();changed=true}
        }
        if(changed) publish()
    }
    private fun publish() {
        onFrames(sources.mapValues {(_,source)->
            val list=cache.entries.filter {it.key.asset==source.first && it.key.page==source.second}
                .sortedBy {it.key.tile.level}.map {PdfTileImage(it.key.tile,it.value.bitmap)}
            PdfLayerFrame(source.first,source.second,list)
        })
    }
    private fun start() {
        if(worker!=null || closed || !scope.isActive) return
        // LAZY assigns ownership before Main.immediate can finish an empty/blocked pass.
        val job=scope.launch(Dispatchers.Main.immediate,start=CoroutineStart.LAZY) {
            var session:PdfService.TileSession?=null;var sessionAsset:String?=null
            var finishedSerial=requestSerial
            val blocked=mutableSetOf<Key>()
            var passSerial=requestSerial
            try {
                while(isActive && !closed) {
                    if(passSerial!=requestSerial) {blocked.clear();passSerial=requestSerial}
                    val key=wanted.firstOrNull {it !in cache && it !in failed && it !in blocked} ?: break
                    val gen=generation;val epoch=sourceEpoch
                    val bytes=key.tile.pixelWidth.toLong()*key.tile.pixelHeight*4
                    var reservation=budget.reserve(bytes)
                    if(reservation==null) {trim();reservation=budget.reserve(bytes)}
                    if(reservation==null) {
                        // Budget pressure is not a render failure. Try smaller tiles, then wait for
                        // another request/retry instead of spinning or permanently poisoning this key.
                        blocked+=key;continue
                    }
                    var result:Bitmap?=null
                    try {
                        budget.gate.withLock {
                            // Demand may have changed while waiting behind a resource decode.
                            if(gen==generation && epoch==sourceEpoch && key in wanted && !closed) {
                                withContext(Dispatchers.IO) {
                                    if(sessionAsset!=key.asset) {session?.close();session=null;session=pdf.tileSession(key.asset);sessionAsset=key.asset}
                                    result=requireNotNull(session).render(key.page,key.tile)
                                }
                            }
                        }
                        ensureActive()
                        val image=result
                        if(image!=null && gen==generation && epoch==sourceEpoch && key in wanted && !closed) {
                            val handle=reservation.publish(image)
                            if(handle!=null) {cache.put(key,handle)?.release();result=null;completedRenders++;evict();publish()}
                            else blocked+=key
                        }
                    } catch(e:CancellationException) {throw e}
                    catch(_:Exception) {
                        if(gen==generation && epoch==sourceEpoch && key in wanted) failed+=key
                    }
                    finally {reservation.close();result?.recycle()}
                }
            } finally {
                finishedSerial=requestSerial
                try {withContext(NonCancellable+Dispatchers.IO) {session?.close()}}
                finally {
                    worker=null
                    // A request can arrive during suspending native-session cleanup.
                    if(!closed && scope.isActive && requestSerial!=finishedSerial) start()
                }
            }
        }
        worker=job;job.start()
    }
    fun retry() {checkMain();if(!closed) {requestSerial++;failed.clear();start()}}
    fun close() {
        checkMain()
        if(closed) return
        closed=true;worker?.cancel();wanted.clear();sources=emptyMap();levels=emptyMap();failed.clear()
        // Published pixels remain GC-owned: a View may still be drawing the previous frame.
        cache.values.forEach {it.release()};cache.clear();budget.removeTrimmer(trimmerOwner);onFrames(emptyMap())
    }
}
