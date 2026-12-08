package org.papernative.notes.render

import android.graphics.Bitmap
import kotlinx.coroutines.sync.Mutex
import java.util.IdentityHashMap

/** Shared accounting for editor resources, tiles and previews. Published pixels are GC-owned.
 * This bounds admitted bitmap allocations, not PDF native memory, GPU memory or process RSS. */
class BitmapBudget(val limit:Long=48L*1024*1024) {
    val gate=Mutex()
    private val external=mutableMapOf<String,List<Bitmap>>()
    private val handles=mutableSetOf<Handle>()
    private var reserved=0L
    private val trimmers=linkedMapOf<String,()->Unit>()
    @Synchronized fun setExternal(owner:String,images:Collection<Bitmap>) {external[owner]=images.toList()}
    @Synchronized fun clearExternal(owner:String) {external.remove(owner)}
    @Synchronized fun registerTrimmer(owner:String,trim:()->Unit) {trimmers[owner]=trim}
    @Synchronized fun removeTrimmer(owner:String) {trimmers.remove(owner)}
    fun trimCaches() {val callbacks=synchronized(this) {trimmers.values.toList()};callbacks.forEach {it()}}
    @Synchronized fun usedBytes():Long {
        val unique=IdentityHashMap<Bitmap,Boolean>()
        external.values.forEach {list->list.forEach {unique[it]=true}}
        handles.forEach {unique[it.bitmap]=true}
        return unique.keys.sumOf {it.allocationByteCount.toLong()}+reserved
    }
    @Synchronized fun availableBytes():Long=(limit-usedBytes()).coerceAtLeast(0)
    @Synchronized fun reserve(bytes:Long):Reservation? {
        require(bytes>0)
        if(bytes>availableBytes()) return null
        reserved+=bytes;return Reservation(bytes)
    }
    inner class Reservation internal constructor(private val bytes:Long) {
        private var open=true
        fun publish(bitmap:Bitmap):Handle?=synchronized(this@BitmapBudget) {
            check(open);open=false;reserved-=bytes
            if(bitmap.allocationByteCount.toLong()>availableBytes()) return@synchronized null
            Handle(bitmap).also {handles+=it}
        }
        fun close()=synchronized(this@BitmapBudget) {if(open) {open=false;reserved-=bytes}}
    }
    inner class Handle internal constructor(val bitmap:Bitmap) {
        /** Drops accounting ownership only; a View/Compose may still be drawing this immutable bitmap. */
        fun release()=synchronized(this@BitmapBudget) {handles.remove(this);Unit}
    }
}
