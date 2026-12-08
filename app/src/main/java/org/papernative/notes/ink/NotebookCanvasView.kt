package org.papernative.notes.ink

import android.content.Context
import android.graphics.*
import android.view.*
import android.widget.OverScroller
import org.papernative.document.DocumentViewport
import org.papernative.document.StrokeEdit
import org.papernative.model.*
import org.papernative.notes.PageScene
import org.papernative.notes.RenderReceipt
import org.papernative.notes.pdf.*
import org.papernative.document.Bounds
import kotlin.math.*

/** One ViewRoot surface and one navigation transform for the entire notebook.
 * The existing page ink engine receives only page-local events; it never owns document scrolling. */
class NotebookCanvasView(context:Context):View(context) {
    data class Options(val tool:Tool=Tool.PEN,val color:Int=Color.BLACK,val width:Float=3f,
        val fingerWriting:Boolean=false,val radius:Float=16f,val wholeEraser:Boolean=false,val editable:Boolean=true)
    val viewport=DocumentViewport()
    var onEdit:(String,StrokeEdit)->RenderReceipt?={_,_->null}
    var onActivePage:(String)->Unit={}
    var onVisiblePages:(List<String>)->Unit={}
    var onPdfViewport:(Long,List<PdfViewportRegion>)->Unit={_,_->}
    private var pdfFrames:Map<String,PdfLayerFrame> = emptyMap()
    var workspaceColor:Int=Color.rgb(231,235,240)
        set(value) {if(field!=value) {field=value;invalidate()}}
    fun setPdfFrames(documentGeneration:Long,frames:Map<String,PdfLayerFrame>) {
        if(documentGeneration!=generation) return
        pdfFrames=frames
        engines.forEach {(id,e)->e.pdfLayer=frames[id]?.takeIf {f->pages.any {it.id==id && it.pdfAssetId==f.assetId && it.pdfPageIndex==f.pageIndex}}}
        invalidate()
    }
    var onSelection:(List<PageElement>)->Unit={}
    var onRetryPage:(String)->Unit={}
    var canEditPage:(String)->Boolean={false}
    var drawCount=0L;private set
    var contentBindCount=0L;private set
    private var generation=-1L
    private var navigation=-1L
    private var pages=emptyList<NotePage>()
    private var scenes:Map<String,PageScene> = emptyMap()
    private val engines=linkedMapOf<String,InkCanvasView>()
    private var options=Options()
    private var active:String?=null
    private var gesturePage:String?=null
    private var gesturePen=false
    private var palmBlocked=false
    private var navId=-1
    private var lastX=0f;private var lastY=0f
    private var downX=0f;private var downY=0f
    private var scrolling=false
    private var velocity:VelocityTracker?=null
    private val fling=OverScroller(context)
    private var flingX=0;private var flingY=0
    private val slop=ViewConfiguration.get(context).scaledTouchSlop
    private var reportedVisible=emptyList<String>()
    private var visiblePosted=false
    private val label=Paint(Paint.ANTI_ALIAS_FLAG).apply {color=Color.DKGRAY;textSize=26f}
    private val placeholder=Paint().apply {color=Color.rgb(255,254,249)}
    private val scaler=ScaleGestureDetector(context,object:ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector:ScaleGestureDetector):Boolean {
            if(gesturePen || palmBlocked) return false
            viewport.zoom(detector.scaleFactor,detector.focusX,detector.focusY)
            changedViewport();return true
        }
    })
    init {isFocusable=true;contentDescription=context.getString(org.papernative.notes.R.string.canvas_description)}

    fun bind(documentGeneration:Long,allPages:List<NotePage>,newScenes:Map<String,PageScene>,activePage:String?,navigationSequence:Long,newOptions:Options) {
        var changed=false
        if(generation!=documentGeneration) {
            cancelGesture();engines.clear();pages=emptyList();scenes=emptyMap();pdfFrames=emptyMap()
            generation=documentGeneration;navigation=-1;reportedVisible=emptyList();active=null;changed=true
        }
        val live=allPages.filterNot {it.trashed}
        if(pages!=live) {
            val anchorId=pages.getOrNull(viewport.activePage() ?: -1)?.id
            val anchorIndex=pages.indexOfFirst {it.id==anchorId}
            val anchor=if(anchorIndex>=0) viewport.toScreen(anchorIndex,0f,0f) else null
            pages=live;viewport.setPageCount(live.size)
            val replacement=live.indexOfFirst {it.id==anchorId}
            if(anchor!=null && replacement>=0) {val now=viewport.toScreen(replacement,0f,0f);viewport.pan(anchor.first-now.first,anchor.second-now.second)}
            if(gesturePage!=null && pages.none {it.id==gesturePage}) cancelGesture()
            changed=true
        }
        if(options!=newOptions) {options=newOptions;engines.values.forEach(::configure);changed=true}
        val removed=engines.keys.filter {it !in newScenes && it!=gesturePage}
        removed.forEach {engines.remove(it)}
        if(removed.isNotEmpty()) changed=true
        if(scenes!==newScenes) {
            newScenes.forEach {(id,scene)->
                val old=scenes[id]
                if(scene.ready && (old?.sequence!=scene.sequence || old?.resourceVersion!=scene.resourceVersion || id !in engines)) {
                    val engine=engines.getOrPut(id) {newEngine(id)}
                    if(old?.sequence!=scene.sequence || engine.sceneBindCount==0L) engine.bind(scene.sequence,scene.strokes,scene.elements)
                    engine.background=scene.background;engine.images=scene.images
                    val page=pages.firstOrNull {it.id==id}
                    engine.pdfLayer=pdfFrames[id]?.takeIf {it.assetId==page?.pdfAssetId && it.pageIndex==page?.pdfPageIndex}
                    engine.paper=pages.firstOrNull {it.id==id}?.paper ?: Paper.BLANK
                    configure(engine);changed=true
                } else if(old!==scene) changed=true
            }
            scenes=newScenes
        }
        // Paper is metadata, and does not require re-reading vectors or fitting the document.
        engines.forEach {(id,e)->val paper=pages.firstOrNull {it.id==id}?.paper ?: Paper.BLANK;if(e.paper!=paper) {e.paper=paper;changed=true}}
        if(active!=activePage && gesturePage==null) {engines[active]?.clearSelection();active=activePage}
        if(navigation!=navigationSequence && gesturePage==null) {
            navigation=navigationSequence
            val index=pages.indexOfFirst {it.id==activePage}
            if(index>=0) viewport.scrollToPage(index)
            changed=true
        }
        if(changed) {contentBindCount++;invalidate();reportVisible()}
    }
    private fun configure(e:InkCanvasView) {
        e.tool=options.tool;e.inkColor=options.color;e.inkWidth=options.width
        e.fingerWriting=options.fingerWriting;e.eraserRadius=options.radius
        e.wholeStrokeEraser=options.wholeEraser;e.editable=options.editable
    }
    private fun newEngine(id:String)=InkCanvasView(context).also {e->
        e.onSubmit={edit->onEdit(id,edit)?.takeIf {(it.pageId==null || it.pageId==id) && (it.documentGeneration==0L || it.documentGeneration==generation)}}
        e.onSelection={if(active==id) onSelection(it)}
        configure(e)
    }
    fun fitPage() {val i=pages.indexOfFirst {it.id==active}.coerceAtLeast(0);viewport.fitPage(i);changedViewport()}
    fun clearSelection() {engines[active]?.clearSelection();invalidate()}
    fun deleteSelection() {engines[active]?.deleteSelection();invalidate()}
    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int) {viewport.resize(w.toFloat(),h.toFloat());changedViewport()}
    override fun onDraw(canvas:Canvas) {
        drawCount++;canvas.save();canvas.clipRect(0,0,width,height);canvas.drawColor(workspaceColor)
        for(i in viewport.visiblePages()) {
            val page=pages.getOrNull(i) ?: continue
            canvas.save();canvas.translate(viewport.offsetX,viewport.offsetY+viewport.pageTop(i)*viewport.scale);canvas.scale(viewport.scale,viewport.scale)
            val scene=scenes[page.id];val engine=engines[page.id]
            if(scene?.ready==true && engine!=null) engine.drawPage(canvas,viewport.scale)
            else {canvas.drawRect(0f,0f,PAGE_WIDTH,PAGE_HEIGHT,placeholder);canvas.drawText(if(scene?.loadError!=null) "Tap to retry / 轻触重试" else "Loading / 正在加载…",40f,65f,label)}
            label.textSize=18f;canvas.drawText("${i+1}",12f,PAGE_HEIGHT-10f,label);label.textSize=26f
            canvas.restore()
        }
        canvas.restore()
    }
    private fun changedViewport() {
        if(gesturePage==null) viewport.activePage()?.let {i->pages.getOrNull(i)?.id?.let(::setActive)}
        invalidate();reportVisible()
    }
    private fun setActive(id:String) {
        if(active==id) return
        engines[active]?.clearSelection();active=id;onSelection(emptyList());onActivePage(id)
    }
    private fun reportVisible() {
        if(visiblePosted) return
        visiblePosted=true
        post {
            visiblePosted=false
            val range=viewport.visiblePages()
            val ids=if(range.isEmpty()) emptyList() else ((range.first-1).coerceAtLeast(0)..(range.last+1).coerceAtMost(pages.lastIndex)).map {pages[it].id}
            if(ids!=reportedVisible) {reportedVisible=ids;onVisiblePages(ids)}
            val regions=range.mapNotNull {index->
                val page=pages.getOrNull(index)?.takeIf {it.pdfAssetId!=null} ?: return@mapNotNull null
                val start=viewport.toPage(index,0f,0f);val end=viewport.toPage(index,width.toFloat(),height.toFloat())
                val l=start.first.coerceIn(0f,PAGE_WIDTH);val t=start.second.coerceIn(0f,PAGE_HEIGHT)
                val r=end.first.coerceIn(0f,PAGE_WIDTH);val b=end.second.coerceIn(0f,PAGE_HEIGHT)
                if(r>l && b>t) PdfViewportRegion(page.id,Bounds(l,t,r,b),viewport.scale) else null
            }
            onPdfViewport(generation,regions)
        }
    }
    private fun dispatchPage(event:MotionEvent,id:String) {
        val index=pages.indexOfFirst {it.id==id};if(index<0) return
        val engine=engines[id] ?: return
        engine.editable=options.editable && canEditPage(id)
        val local=MotionEvent.obtain(event)
        val matrix=Matrix().apply {setValues(floatArrayOf(1f/viewport.scale,0f,-viewport.offsetX/viewport.scale,0f,1f/viewport.scale,-viewport.offsetY/viewport.scale-viewport.pageTop(index),0f,0f,1f))}
        try {local.transform(matrix);engine.onPageTouch(local)} finally {local.recycle()}
        invalidate()
    }
    private fun cancelGesture() {
        gesturePage?.let {engines[it]?.cancelGesture()};gesturePage=null;gesturePen=false
        fling.abortAnimation();velocity?.recycle();velocity=null;navId=-1;scrolling=false
    }
    override fun onTouchEvent(e:MotionEvent):Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        if(e.actionMasked==MotionEvent.ACTION_CANCEL) {cancelGesture();palmBlocked=false;invalidate();return true}
        val i=e.actionIndex
        if(e.actionMasked==MotionEvent.ACTION_DOWN) {
            cancelGesture();palmBlocked=false
            velocity=VelocityTracker.obtain();velocity?.addMovement(e)
        }
        val penIndex=(0 until e.pointerCount).firstOrNull {e.getToolType(it)==MotionEvent.TOOL_TYPE_STYLUS || e.getToolType(it)==MotionEvent.TOOL_TYPE_ERASER}
        val down=e.actionMasked==MotionEvent.ACTION_DOWN || e.actionMasked==MotionEvent.ACTION_POINTER_DOWN
        val actionPen=e.getToolType(i)==MotionEvent.TOOL_TYPE_STYLUS || e.getToolType(i)==MotionEvent.TOOL_TYPE_ERASER
        if(penIndex!=null) palmBlocked=true
        if(down && actionPen && !gesturePen) {
            gesturePage?.let {engines[it]?.cancelGesture()};gesturePage=null
            val index=viewport.hitPage(e.getX(i),e.getY(i))
            val id=index?.let {pages[it].id}
            if(id!=null && canEditPage(id) && scenes[id]?.ready==true) {
                setActive(id);gesturePage=id;gesturePen=true;dispatchPage(e,id)
            }
            return true
        }
        if(gesturePen) {
            gesturePage?.let {dispatchPage(e,it)}
            if(e.actionMasked==MotionEvent.ACTION_UP || (e.actionMasked==MotionEvent.ACTION_POINTER_UP && actionPen)) {gesturePage=null;gesturePen=false;navId=-1}
            return true
        }
        if(palmBlocked) {if(e.actionMasked==MotionEvent.ACTION_UP) palmBlocked=false;return true}
        if(down && e.pointerCount==1 && (options.fingerWriting || options.tool==Tool.LASSO)) {
            val index=viewport.hitPage(e.x,e.y);val id=index?.let {pages[it].id}
            if(id!=null && canEditPage(id) && scenes[id]?.ready==true) {setActive(id);gesturePage=id;dispatchPage(e,id);return true}
        }
        if(gesturePage!=null) {
            if(e.pointerCount>1) {engines[gesturePage]?.cancelGesture();gesturePage=null;navId=-1}
            else {
                val id=requireNotNull(gesturePage);dispatchPage(e,id)
                if(e.actionMasked==MotionEvent.ACTION_UP) gesturePage=null
                return true
            }
        }
        scaler.onTouchEvent(e);velocity?.addMovement(e)
        if(down) {
            navId=e.getPointerId(i);lastX=e.getX(i);lastY=e.getY(i);downX=lastX;downY=lastY
            if(e.pointerCount>1) scrolling=true
        }
        if(e.actionMasked==MotionEvent.ACTION_POINTER_UP) {
            val replacement=(0 until e.pointerCount).firstOrNull {it!=i}
            navId=replacement?.let {e.getPointerId(it)} ?: -1
            if(replacement!=null) {lastX=e.getX(replacement);lastY=e.getY(replacement);downX=lastX;downY=lastY}
        }
        if(e.actionMasked==MotionEvent.ACTION_MOVE) {
            val p=e.findPointerIndex(navId)
            if(p>=0) {
                val x=e.getX(p);val y=e.getY(p)
                if(hypot(x-downX,y-downY)>slop) scrolling=true
                if(scrolling && !scaler.isInProgress) {viewport.pan(x-lastX,y-lastY);changedViewport()}
                lastX=x;lastY=y
            }
        }
        if(e.actionMasked==MotionEvent.ACTION_UP) {
            if(scrolling) {
                velocity?.computeCurrentVelocity(1000)
                val vx=velocity?.getXVelocity(navId) ?: 0f;val vy=velocity?.getYVelocity(navId) ?: 0f
                flingX=0;flingY=0;fling.fling(0,0,vx.toInt(),vy.toInt(),-1_000_000,1_000_000,-1_000_000,1_000_000);postInvalidateOnAnimation()
            } else viewport.hitPage(e.x,e.y)?.let {idx->val id=pages[idx].id;if(scenes[id]?.loadError!=null) onRetryPage(id) else setActive(id)}
            velocity?.recycle();velocity=null;navId=-1;scrolling=false;performClick()
        }
        return true
    }
    override fun computeScroll() {
        if(fling.computeScrollOffset()) {
            viewport.pan((fling.currX-flingX).toFloat(),(fling.currY-flingY).toFloat());flingX=fling.currX;flingY=fling.currY
            changedViewport();postInvalidateOnAnimation()
        }
    }
    override fun onDetachedFromWindow() {cancelGesture();super.onDetachedFromWindow()}
    override fun performClick():Boolean {super.performClick();return true}
}
