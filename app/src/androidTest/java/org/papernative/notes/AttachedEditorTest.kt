package org.papernative.notes

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.*
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.papernative.model.Paper
import org.papernative.notes.ink.NotebookCanvasView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Covers the real Compose host, Android ViewRoot, hardware frames and production save state. */
@RunWith(AndroidJUnit4::class)
class AttachedEditorTest {
    private val instrumentation=InstrumentationRegistry.getInstrumentation()
    private fun main(block:()->Unit)=instrumentation.runOnMainSync(block)
    private suspend fun waitUntil(condition:()->Boolean) {withTimeout(30_000) {while(!condition()) delay(25)};instrumentation.waitForIdleSync()}
    @Test fun realComposeSavingToSavedKeepsSurfaceViewportAndPixels()=runBlocking {
        val activity=instrumentation.startActivitySync(Intent(instrumentation.targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        var model:EditorViewModel?=null
        val gate=CompletableDeferred<Unit>()
        try {
            main {model=ViewModelProvider(activity)[EditorViewModel::class.java]}
            val vm=requireNotNull(model);waitUntil {!vm.state.value.busy}
            main {vm.create("Attached-${System.nanoTime()}",Paper.BLANK)}
            waitUntil {!vm.state.value.busy && vm.state.value.canDraw}
            var host:NotebookCanvasView?=null
            waitUntil {main {host=find(activity.window.decorView)};host!=null && requireNotNull(host).width>0}
            val canvas=requireNotNull(host)
            main {vm.beforeSave={_,_->gate.await()}}
            var x=0f;var y=0f;var end=0f;var scale=0f;var offset=0f
            main {
                val p=canvas.viewport.toScreen(0,250f,350f);x=p.first;y=p.second
                end=canvas.viewport.toScreen(0,650f,350f).first
                scale=canvas.viewport.scale;offset=canvas.viewport.offsetY
                send(canvas,MotionEvent.ACTION_DOWN,x,y,10)
                send(canvas,MotionEvent.ACTION_MOVE,end,y,20)
            }
            val moving=capture(activity,canvas)
            main {send(canvas,MotionEvent.ACTION_UP,end,y,30,0f)}
            waitUntil {vm.state.value.pending==1}
            val pending=capture(activity,canvas)
            val binds=canvas.contentBindCount
            gate.complete(Unit)
            waitUntil {vm.state.value.pending==0}
            val saved=capture(activity,canvas)
            try {
                main {assertSame(canvas,find(activity.window.decorView));assertEquals(scale,canvas.viewport.scale,0f);assertEquals(offset,canvas.viewport.offsetY,0f)}
                assertEquals(binds,canvas.contentBindCount)
                val left=(x+10).toInt().coerceAtLeast(0);val right=(end-10).toInt().coerceAtMost(saved.width-1)
                val top=(y-5).toInt().coerceAtLeast(0);val bottom=(y+5).toInt().coerceAtMost(saved.height-1)
                assertTrue(right>left)
                var dark=0
                for(py in top..bottom) for(px in left..right) {
                    val color=moving.getPixel(px,py)
                    assertEquals("UP frame changed established ink at $px,$py",color,pending.getPixel(px,py))
                    assertEquals("Save completion changed ink at $px,$py",color,saved.getPixel(px,py))
                    if(android.graphics.Color.red(color)<100) dark++
                }
                assertTrue("No actual hardware ink pixels captured",dark>0)
            } finally {moving.recycle();pending.recycle();saved.recycle()}
        } finally {
            gate.complete(Unit)
            main {model?.beforeSave=null;activity.finish()}
        }
    }
    private fun find(view:View):NotebookCanvasView? {
        if(view is NotebookCanvasView) return view
        if(view is ViewGroup) for(i in 0 until view.childCount) find(view.getChildAt(i))?.let {return it}
        return null
    }
    private fun capture(activity:MainActivity,view:View):Bitmap {
        // Wait for a completed frame, not merely a synchronous View.draw call.
        val frame=CountDownLatch(1)
        main {view.postOnAnimation {view.postOnAnimation {frame.countDown()}}}
        check(frame.await(10,TimeUnit.SECONDS))
        val result=Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)
        val latch=CountDownLatch(1);var status=-1
        main {val xy=IntArray(2);view.getLocationInWindow(xy)
            PixelCopy.request(activity.window,Rect(xy[0],xy[1],xy[0]+view.width,xy[1]+view.height),result,{status=it;latch.countDown()},Handler(Looper.getMainLooper()))}
        check(latch.await(10,TimeUnit.SECONDS));check(status==PixelCopy.SUCCESS) {"PixelCopy failed: $status"}
        return result
    }
    private fun send(view:View,action:Int,x:Float,y:Float,time:Long,pressure:Float=1f) {
        val props=MotionEvent.PointerProperties().apply {id=7;toolType=MotionEvent.TOOL_TYPE_STYLUS}
        val coords=MotionEvent.PointerCoords().apply {this.x=x;this.y=y;this.pressure=pressure}
        val event=MotionEvent.obtain(0,time,action,1,arrayOf(props),arrayOf(coords),0,0,1f,1f,0,0,InputDevice.SOURCE_STYLUS,0)
        try {view.dispatchTouchEvent(event)} finally {event.recycle()}
    }
}
