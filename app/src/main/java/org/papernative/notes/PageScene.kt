package org.papernative.notes

import android.graphics.Bitmap
import org.papernative.model.PageElement
import org.papernative.model.Stroke

/** Immutable, page-owned renderer input. Published bitmaps are released by GC, never recycled. */
data class PageScene(
    val pageId:String,
    val sequence:Long=0,
    val strokes:List<Stroke> = emptyList(),
    val elements:List<PageElement> = emptyList(),
    val background:Bitmap?=null,
    val images:Map<String,Bitmap> = emptyMap(),
    val ready:Boolean=false,
    val loading:Boolean=false,
    val loadError:String?=null,
    val resourceVersion:Long=0,
)
