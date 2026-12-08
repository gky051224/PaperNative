package org.papernative.notes.ink
import android.content.Context
import android.graphics.*
import android.os.Build
import android.view.*
import org.papernative.document.*
import org.papernative.model.*
import org.papernative.notes.RenderReceipt
import org.papernative.notes.render.PageContentRenderer
import kotlin.math.*

class InkCanvasView(context:Context):View(context) {
    var tool=Tool.PEN
    var inkColor=Color.rgb(35,47,66);var inkWidth=3f
    var fingerWriting=false;var editable=true;var paper=Paper.RULED
    var eraserRadius=16f;var wholeStrokeEraser=false
    var background:Bitmap?=null;var images:Map<String,Bitmap> = emptyMap()
    var pdfLayer:org.papernative.notes.pdf.PdfLayerFrame?=null
    // Compatibility callback for tests. Production uses accepted edit receipts.
    var onStroke:(Stroke)->Unit={};var onErase:(List<Stroke>)->Unit={}
    var onSubmit:((StrokeEdit)->RenderReceipt?)?=null
    var onSelection:(List<PageElement>)->Unit={}
    private var boundSequence=-1L;private var localSequence=-1L
    private var gestureId=newId();private var gestureOrder=0L
    private var leftPage=false
    private var preparedStrokes:List<Stroke>?=null;private var preparedElements:List<PageElement>?=null
    private var prepared:PageContentRenderer.Prepared?=null
    var drawCount=0L;private set
    var sceneBindCount=0L;private set
    private var pageScreenScale=1f
    private val overlay=Paint(Paint.ANTI_ALIAS_FLAG)
    val hasInput get()=pointer>=0
    fun cancelGesture() {cancelInput();invalidate()}
    var strokes:List<Stroke> = emptyList();private set
    var elements:List<PageElement> = emptyList();private set
    fun bind(sequence:Long,strokes:List<Stroke>,elements:List<PageElement>) {
        if(sequence<localSequence || sequence<boundSequence) return
        if(sequence==boundSequence && this.strokes===strokes && this.elements===elements) return
        if(sequence>localSequence) clearSelection()
        boundSequence=sequence;localSequence=sequence;this.strokes=strokes;this.elements=elements;sceneBindCount++;invalidate()
    }
    private val viewport=ViewportTransform()
    private var pointer=-1;private var activeStylus=false;private var palmBlocked=false
    private var gestureTool=Tool.PEN;private var gestureColor=inkColor;private var gestureWidth=inkWidth
    private var points=ArrayList<InkPoint>();private val gesturePath=mutableListOf<Pair<Float,Float>>()
    private var preview:StrokeEdit?=null
    private var eraserScene:List<Stroke> = emptyList()
    private var eraseLast:Pair<Float,Float>?=null
    private var selection:Selection?=null
    private var selectionBounds:Bounds?=null
    private var dragging=false;private var resizing=false
    private var startX=0f;private var startY=0f;private var lastX=0f;private var lastY=0f
    private var panning=false;private var paintOrder=System.currentTimeMillis()
    private val scaler=ScaleGestureDetector(context,object:ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d:ScaleGestureDetector):Boolean {
            if(pointer>=0 || palmBlocked) return false
            viewport.zoom(d.scaleFactor,d.focusX,d.focusY);invalidate();return true
        }
    })
    init {isFocusable=true;contentDescription=context.getString(org.papernative.notes.R.string.canvas_description)}
    fun fitPage() {viewport.fit(width.toFloat(),height.toFloat());invalidate()}
    fun clearSelection() {selection=null;selectionBounds=null;onSelection(emptyList());invalidate()}
    fun deleteSelection() {selection?.let {submit(StrokeEdit(removed=it.strokes,removedElements=it.elements))};clearSelection()}
    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int) {
        if(oldw<=0 || oldh<=0) fitPage()
        else if(w!=oldw || h!=oldh) {val anchor=viewport.toPage(oldw/2f,oldh/2f);val scale=viewport.scale;viewport.fit(w.toFloat(),h.toFloat());viewport.zoom(scale/viewport.scale,w/2f,h/2f);val now=viewport.toScreen(anchor.first,anchor.second);viewport.pan(w/2f-now.first,h/2f-now.second);invalidate()}
    }
    /** Production document host supplies page-local coordinates and owns scroll/pinch. */
    fun onPageTouch(e:MotionEvent):Boolean {
        val pen=(0 until e.pointerCount).any {e.getToolType(it)==MotionEvent.TOOL_TYPE_STYLUS || e.getToolType(it)==MotionEvent.TOOL_TYPE_ERASER}
        if(!hasInput && !(pen || fingerWriting || tool==Tool.LASSO)) return false
        return handleTouch(e,true)
    }
    override fun onDetachedFromWindow() {cancelInput();super.onDetachedFromWindow()}
    override fun onDraw(canvas:Canvas) {
        super.onDraw(canvas);canvas.clipRect(0,0,width,height);canvas.drawColor(Color.rgb(225,230,236))
        canvas.save();canvas.translate(viewport.offsetX,viewport.offsetY);canvas.scale(viewport.scale,viewport.scale)
        drawPage(canvas,viewport.scale)
        canvas.restore()
    }
    fun drawPage(canvas:Canvas,screenScale:Float) {
        drawCount++;pageScreenScale=screenScale
        canvas.save();canvas.clipRect(0f,0f,PAGE_WIDTH,PAGE_HEIGHT)
        val edit=preview
        val sceneStrokes=edit?.applyTo(strokes) ?: strokes
        val sceneElements=edit?.applyElements(elements) ?: elements
        val live=if(points.isNotEmpty() && (gestureTool==Tool.PEN || gestureTool==Tool.HIGHLIGHTER)) Stroke(id=gestureId,tool=gestureTool,color=gestureColor,width=gestureWidth,points=points,paintOrder=gestureOrder) else null
        if(preparedStrokes!==sceneStrokes || preparedElements!==sceneElements) {prepared=PageContentRenderer.Prepared(sceneStrokes,sceneElements);preparedStrokes=sceneStrokes;preparedElements=sceneElements}
        PageContentRenderer.draw(canvas,paper,sceneStrokes,sceneElements,background,images,prepared,live,pdfLayer)
        overlay.apply {color=Color.rgb(36,89,184);style=Paint.Style.STROKE;strokeWidth=2f/screenScale}
        if(tool==Tool.LASSO && gesturePath.isNotEmpty() && !dragging) {
            val path=Path();path.moveTo(gesturePath[0].first,gesturePath[0].second);gesturePath.drop(1).forEach {path.lineTo(it.first,it.second)};canvas.drawPath(path,overlay)
        }
        selectionBounds?.let {b->
            canvas.drawRect(b.left,b.top,b.right,b.bottom,overlay)
            overlay.style=Paint.Style.FILL;canvas.drawCircle(b.right,b.bottom,8f/screenScale,overlay)
        }
        if(gestureTool==Tool.ERASER && gesturePath.isNotEmpty()) {val p=gesturePath.last();canvas.drawCircle(p.first,p.second,eraserRadius,overlay)}
        canvas.restore()
    }
    private fun submit(edit:StrokeEdit) {
        val callback=onSubmit
        if(callback!=null) {
            val receipt=callback(edit) ?: return
            // Atomic native handoff: the accepted edit stays in the scene before provisional ink is cleared.
            strokes=receipt.edit.applyTo(strokes);elements=receipt.edit.applyElements(elements);localSequence=receipt.sequence
        } else {
            if(edit.added.isNotEmpty()) edit.added.forEach {onStroke(it)}
            if(edit.removed.isNotEmpty()) onErase(edit.removed)
            strokes=edit.applyTo(strokes);elements=edit.applyElements(elements)
        }
        invalidate()
    }
    override fun onTouchEvent(e:MotionEvent):Boolean=handleTouch(e,false)
    private fun handleTouch(e:MotionEvent,pageLocal:Boolean):Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        if(e.actionMasked==MotionEvent.ACTION_CANCEL) {cancelInput();invalidate();return true}
        val i=e.actionIndex
        if(e.actionMasked==MotionEvent.ACTION_DOWN) {palmBlocked=false;panning=false}
        val stylus=(0 until e.pointerCount).any {e.getToolType(it)==MotionEvent.TOOL_TYPE_STYLUS || e.getToolType(it)==MotionEvent.TOOL_TYPE_ERASER}
        if(stylus) palmBlocked=true
        if(e.actionMasked==MotionEvent.ACTION_DOWN || e.actionMasked==MotionEvent.ACTION_POINTER_DOWN) {
            val type=e.getToolType(i);val pen=type==MotionEvent.TOOL_TYPE_STYLUS || type==MotionEvent.TOOL_TYPE_ERASER
            if(pen && pointer>=0) cancelProvisional()
            if(editable && pointer<0 && (pen || (!palmBlocked && e.pointerCount==1 && (fingerWriting || tool==Tool.LASSO)))) {
                pointer=e.getPointerId(i);activeStylus=pen
                gestureTool=if(type==MotionEvent.TOOL_TYPE_ERASER) Tool.ERASER else tool
                // Rear eraser always uses local erasing, independent of the toolbar setting.
                rearEraser=type==MotionEvent.TOOL_TYPE_ERASER
                gestureColor=inkColor;gestureWidth=inkWidth;points.clear();gesturePath.clear();preview=null
                leftPage=false;gestureId=newId();gestureOrder=max(max(strokes.maxOfOrNull {it.paintOrder}?:0L,elements.maxOfOrNull {it.paintOrder}?:0L)+1,System.currentTimeMillis())
                eraserScene=strokes;eraseLast=null
                val p=if(pageLocal) e.getX(i) to e.getY(i) else viewport.toPage(e.getX(i),e.getY(i));startX=p.first;startY=p.second
                val b=selectionBounds
                dragging=gestureTool==Tool.LASSO && b!=null && p.first in b.left..(b.right+20) && p.second in b.top..(b.bottom+20)
                resizing=dragging && b!=null && hypot(p.first-b.right,p.second-b.bottom)<30f/(if(pageLocal) pageScreenScale else viewport.scale)
                if(gestureTool==Tool.LASSO && !dragging) clearSelection()
                sample(e,i,-1,pageLocal);invalidate();return true
            }
            if(!pen && pointer>=0 && !activeStylus && e.pointerCount>1) {cancelProvisional();panning=false}
        }
        if(pointer>=0) {
            val p=e.findPointerIndex(pointer);if(p<0) {cancelInput();return true}
            if(e.actionMasked==MotionEvent.ACTION_MOVE) {for(h in 0 until e.historySize) sample(e,p,h,pageLocal);sample(e,p,-1,pageLocal);invalidate()}
            if((e.actionMasked==MotionEvent.ACTION_UP || e.actionMasked==MotionEvent.ACTION_POINTER_UP) && e.getPointerId(i)==pointer) {
                val cancelled=Build.VERSION.SDK_INT>=33 && (e.flags and MotionEvent.FLAG_CANCELED)!=0
                if(!cancelled && editable) {
                    for(h in 0 until e.historySize) sample(e,p,h,pageLocal)
                    sample(e,p,-1,pageLocal,true)
                    when(gestureTool) {
                        Tool.PEN,Tool.HIGHLIGHTER->if(points.isNotEmpty()) {submit(StrokeEdit(added=normalizeStroke(Stroke(id=gestureId,tool=gestureTool,color=gestureColor,width=gestureWidth,points=points.toList(),paintOrder=gestureOrder))))}
                        Tool.ERASER->preview?.let {submit(it)}
                        Tool.LASSO->if(dragging) {preview?.let {edit->submit(edit);selection=Selection(edit.added,edit.addedElements);selectionBounds=SelectionGeometry.bounds(requireNotNull(selection));onSelection(edit.addedElements)}} else {
                            selection=SelectionGeometry.select(strokes,elements,gesturePath.toList())
                            selectionBounds=selection?.takeIf {it.strokes.isNotEmpty() || it.elements.isNotEmpty()}?.let {SelectionGeometry.bounds(it)}
                            onSelection(selection?.elements ?: emptyList())
                        }
                    }
                }
                cancelProvisional();invalidate()
            }
            return true
        }
        if(pageLocal) return true
        if(!palmBlocked && !stylus) {
            scaler.onTouchEvent(e)
            if(e.actionMasked==MotionEvent.ACTION_DOWN || e.actionMasked==MotionEvent.ACTION_POINTER_DOWN) {lastX=e.x;lastY=e.y;panning=true}
            if(e.actionMasked==MotionEvent.ACTION_MOVE && panning && !scaler.isInProgress) {viewport.pan(e.x-lastX,e.y-lastY);invalidate()}
            lastX=e.x;lastY=e.y
        }
        if(e.actionMasked==MotionEvent.ACTION_UP) {palmBlocked=false;panning=false;performClick()}
        return true
    }
    private var rearEraser=false
    private fun sample(e:MotionEvent,i:Int,h:Int,pageLocal:Boolean=false,terminal:Boolean=false) {
        val x=if(h<0) e.getX(i) else e.getHistoricalX(i,h);val y=if(h<0) e.getY(i) else e.getHistoricalY(i,h)
        val p=if(pageLocal) x to y else viewport.toPage(x,y);if(!p.first.isFinite() || !p.second.isFinite()) return
        if(gestureTool==Tool.ERASER) {
            if(eraseLast?.let {hypot(it.first-p.first,it.second-p.second)<1f}==true) return
            val path=listOfNotNull(eraseLast,p)
            val delta=PartialEraser.erase(eraserScene,path,eraserRadius,wholeStrokeEraser && !rearEraser)
            eraserScene=delta.applyTo(eraserScene);eraseLast=p;gesturePath.clear();gesturePath+=p
            val original=strokes.associateBy {it.id};val current=eraserScene.associateBy {it.id}
            preview=StrokeEdit(removed=strokes.filter {current[it.id]!=it},added=eraserScene.filter {original[it.id]!=it});return
        }
        if(gestureTool==Tool.LASSO) {
            if(dragging) selection?.let {s->
                val b=SelectionGeometry.bounds(s)
                val scale=if(resizing) ((p.first-b.left)/(b.right-b.left).coerceAtLeast(1f)).coerceAtLeast(0.05f) else 1f
                preview=SelectionGeometry.transform(s,if(resizing) 0f else p.first-startX,if(resizing) 0f else p.second-startY,scale)
            } else if(gesturePath.size<10_000) gesturePath+=p
            return
        }
        if(leftPage || points.size>=MAX_POINTS) return
        if(p.first !in 0f..PAGE_WIDTH || p.second !in 0f..PAGE_HEIGHT) {
            // Stop this gesture at the first boundary. Re-entry must not bridge an off-page excursion.
            val last=points.lastOrNull()
            if(last!=null) {
                val dx=p.first-last.x;val dy=p.second-last.y;var t=1f
                if(dx>0) t=min(t,(PAGE_WIDTH-last.x)/dx) else if(dx<0) t=min(t,-last.x/dx)
                if(dy>0) t=min(t,(PAGE_HEIGHT-last.y)/dy) else if(dy<0) t=min(t,-last.y/dy)
                points.add(last.copy(x=(last.x+dx*t).coerceIn(0f,PAGE_WIDTH),y=(last.y+dy*t).coerceIn(0f,PAGE_HEIGHT)))
            }
            leftPage=true;return
        }
        val pressure=if(h<0) e.getPressure(i) else e.getHistoricalPressure(i,h)
        val time=if(h<0) e.eventTime else e.getHistoricalEventTime(h)
        val tilt=e.getAxisValue(MotionEvent.AXIS_TILT,i).takeIf {it.isFinite()} ?: 0f
        val orientation=e.getOrientation(i).takeIf {it.isFinite()} ?: 0f
        val last=points.lastOrNull()
        if(last!=null && hypot(p.first-last.x,p.second-last.y)<0.01f) return
        // A release event reports loss of contact, not a new zero-width tail sample.
        // Keep the last pressure for genuine final movement; don't rewrite earlier samples.
        val safePressure=if(terminal && pressure<=0f && last!=null) last.pressure else (pressure.takeIf {it.isFinite()} ?: 0.5f).coerceIn(0f,1f)
        points.add(InkPoint(p.first,p.second,safePressure,max(time,last?.timeMillis ?: 0),tilt,orientation))
    }
    private fun cancelProvisional() {pointer=-1;activeStylus=false;points=ArrayList();gesturePath.clear();preview=null;dragging=false;resizing=false}
    private fun cancelInput() {cancelProvisional();panning=false;palmBlocked=false}
    override fun performClick():Boolean {super.performClick();return true}
}
