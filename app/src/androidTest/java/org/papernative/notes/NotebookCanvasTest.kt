package org.papernative.notes

import android.graphics.*
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.papernative.model.*
import org.papernative.notes.ink.NotebookCanvasView

@RunWith(AndroidJUnit4::class)
class NotebookCanvasTest {
    private val instrumentation=InstrumentationRegistry.getInstrumentation()
    @Test fun twoPagesShareViewportSavingOnlyBindIsNoOpAndStrokeKeepsStartingPage() {
        instrumentation.runOnMainSync {
            val host=NotebookCanvasView(instrumentation.targetContext)
            val a=NotePage("a","book",0,Paper.BLANK);val b=NotePage("b","book",1,Paper.GRID)
            val pages=listOf(a,b)
            var scenes=mapOf("a" to PageScene("a",ready=true),"b" to PageScene("b",ready=true))
            var active="a";host.onActivePage={active=it};host.canEditPage={true}
            val submitted=mutableListOf<String>()
            host.onEdit={id,edit->
                submitted+=id;val old=requireNotNull(scenes[id]);val next=old.copy(sequence=old.sequence+1,strokes=edit.applyTo(old.strokes),elements=edit.applyElements(old.elements))
                scenes=scenes+(id to next);RenderReceipt(next.sequence,edit,id,1)
            }
            val options=NotebookCanvasView.Options(width=12f)
            host.layout(0,0,1032,1000);host.bind(1,pages,scenes,active,0,options)
            val x=host.viewport.toScreen(0,500f,400f).first;val y=host.viewport.toScreen(0,500f,400f).second
            send(host,MotionEvent.ACTION_DOWN,x,y,10,MotionEvent.TOOL_TYPE_STYLUS)
            send(host,MotionEvent.ACTION_MOVE,x+150,y,20,MotionEvent.TOOL_TYPE_STYLUS)
            send(host,MotionEvent.ACTION_UP,x+150,y,30,MotionEvent.TOOL_TYPE_STYLUS,0f)
            assertEquals(listOf("a"),submitted)
            val before=draw(host)
            host.bind(1,pages,scenes,active,0,options)
            val count=host.contentBindCount;val scale=host.viewport.scale;val offset=host.viewport.offsetY
            repeat(5) {host.bind(1,pages,scenes,active,0,options)}
            assertEquals(count,host.contentBindCount)
            assertEquals(scale,host.viewport.scale,0f);assertEquals(offset,host.viewport.offsetY,0f)
            val after=draw(host);assertTrue(before.sameAs(after));before.recycle();after.recycle()
            // Scroll into the gap so adjacent pages are visible together, without selection replacing the View.
            host.viewport.pan(0f,-1000f)
            assertEquals(0..1,host.viewport.visiblePages())
            val lower=host.viewport.toScreen(1,200f,100f)
            send(host,MotionEvent.ACTION_DOWN,lower.first,lower.second,40,MotionEvent.TOOL_TYPE_STYLUS)
            send(host,MotionEvent.ACTION_UP,lower.first+100,lower.second,50,MotionEvent.TOOL_TYPE_STYLUS)
            assertEquals(listOf("a","b"),submitted)
            assertEquals("b",active)
            assertTrue(requireNotNull(scenes["b"]).strokes.single().points.all {it.y in 99f..101f})
        }
    }
    @Test fun committedInkStaysAboveImageAndZeroPressureUpDoesNotShrinkTail() {
        instrumentation.runOnMainSync {
            val host=NotebookCanvasView(instrumentation.targetContext);host.layout(0,0,1032,1000)
            val image=Bitmap.createBitmap(50,50,Bitmap.Config.ARGB_8888).apply {eraseColor(Color.GREEN)}
            val element=PageElement(kind=ElementKind.IMAGE,x=100f,y=200f,width=700f,height=500f,paintOrder=System.currentTimeMillis()+10000,assetId="image")
            val page=NotePage("page","book",0,Paper.BLANK)
            var scene=PageScene("page",elements=listOf(element),images=mapOf("image" to image),ready=true)
            host.canEditPage={true};host.onEdit={id,edit->scene=scene.copy(sequence=1,strokes=edit.applyTo(scene.strokes));RenderReceipt(1,edit,id,1)}
            host.bind(1,listOf(page),mapOf("page" to scene),"page",0,NotebookCanvasView.Options(width=16f))
            val start=host.viewport.toScreen(0,200f,400f);val end=host.viewport.toScreen(0,700f,400f)
            send(host,MotionEvent.ACTION_DOWN,start.first,start.second,10,MotionEvent.TOOL_TYPE_STYLUS)
            send(host,MotionEvent.ACTION_MOVE,end.first,end.second,20,MotionEvent.TOOL_TYPE_STYLUS)
            val moving=draw(host)
            send(host,MotionEvent.ACTION_UP,end.first,end.second,30,MotionEvent.TOOL_TYPE_STYLUS,0f)
            val lifted=draw(host)
            assertTrue(moving.sameAs(lifted));assertTrue(scene.strokes.single().paintOrder>element.paintOrder)
            assertEquals(1f,scene.strokes.single().points.last().pressure,0f)
            moving.recycle();lifted.recycle();image.recycle()
        }
    }
    @Test fun realFinalMovementOnZeroPressureReleaseIsPreserved() {
        instrumentation.runOnMainSync {
            val host=NotebookCanvasView(instrumentation.targetContext);host.layout(0,0,1032,1000)
            val page=NotePage("page","book",0,Paper.BLANK)
            var accepted:Stroke?=null
            host.canEditPage={true}
            host.onEdit={id,edit->accepted=edit.added.single();RenderReceipt(1,edit,id,1)}
            host.bind(1,listOf(page),mapOf("page" to PageScene("page",ready=true)),"page",0,NotebookCanvasView.Options())
            val start=host.viewport.toScreen(0,200f,400f)
            val middle=host.viewport.toScreen(0,400f,400f)
            val end=host.viewport.toScreen(0,500f,420f)
            send(host,MotionEvent.ACTION_DOWN,start.first,start.second,10,MotionEvent.TOOL_TYPE_STYLUS)
            send(host,MotionEvent.ACTION_MOVE,middle.first,middle.second,20,MotionEvent.TOOL_TYPE_STYLUS)
            send(host,MotionEvent.ACTION_UP,end.first,end.second,30,MotionEvent.TOOL_TYPE_STYLUS,0f)
            val last=requireNotNull(accepted).points.last()
            assertEquals(500f,last.x,0.01f);assertEquals(420f,last.y,0.01f)
            assertEquals(1f,last.pressure,0f)
        }
    }
    private fun draw(view:NotebookCanvasView)=Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888).also {view.draw(Canvas(it))}
    private fun send(view:NotebookCanvasView,action:Int,x:Float,y:Float,time:Long,type:Int,pressure:Float=1f) {
        val props=MotionEvent.PointerProperties().apply {id=7;toolType=type}
        val coords=MotionEvent.PointerCoords().apply {this.x=x;this.y=y;this.pressure=pressure}
        val event=MotionEvent.obtain(0,time,action,1,arrayOf(props),arrayOf(coords),0,0,1f,1f,0,0,InputDevice.SOURCE_STYLUS,0)
        try {view.onTouchEvent(event)} finally {event.recycle()}
    }
}
