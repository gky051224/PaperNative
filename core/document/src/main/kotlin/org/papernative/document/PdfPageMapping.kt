package org.papernative.document

import org.papernative.model.PAGE_HEIGHT
import org.papernative.model.PAGE_WIDTH
import kotlin.math.min

/** Aspect-preserving, centered PDF content rectangle on the canonical 1000 x 1414 page. */
data class PdfPageMapping(val left: Float, val top: Float, val width: Float, val height: Float) {
    companion object {
        fun fit(sourceWidth: Float, sourceHeight: Float): PdfPageMapping {
            require(sourceWidth.isFinite() && sourceWidth > 0f)
            require(sourceHeight.isFinite() && sourceHeight > 0f)
            // Double intermediates also support very large/small finite Float dimensions.
            val scale = min(PAGE_WIDTH / sourceWidth.toDouble(), PAGE_HEIGHT / sourceHeight.toDouble())
            val width = (sourceWidth * scale).toFloat()
            val height = (sourceHeight * scale).toFloat()
            require(width > 0f && height > 0f) { "PDF aspect ratio cannot be represented" }
            return PdfPageMapping((PAGE_WIDTH - width) / 2f, (PAGE_HEIGHT - height) / 2f, width, height)
        }

        fun fit(sourceWidth: Int, sourceHeight: Int): PdfPageMapping =
            fit(sourceWidth.toFloat(), sourceHeight.toFloat())
    }
}
