package org.papernative.document

import org.junit.Assert.*
import org.junit.Test
import org.papernative.model.*

class PdfTileGeometryTest {
    @Test fun zoomAndSamePagePanChangeRealRasterDemand() {
        val a=PdfTileGeometry.plan(Bounds(0f,0f,500f,500f),1f)
        val b=PdfTileGeometry.plan(Bounds(0f,0f,500f,500f),4f)
        assertTrue(b.first().rasterScale>a.first().rasterScale)
        val c=PdfTileGeometry.plan(Bounds(500f,500f,700f,700f),4f)
        assertNotEquals(b,c)
    }
    @Test fun everyPointIsCoveredExactlyOnceIncludingPageEdges() {
        val tiles=PdfTileGeometry.plan(Bounds(-20f,-20f,PAGE_WIDTH+20,PAGE_HEIGHT+20),1f)
        for(y in 0 until PAGE_HEIGHT.toInt() step 17) for(x in 0 until PAGE_WIDTH.toInt() step 19) {
            assertEquals(1,tiles.count {x>=it.left && x<it.right && y>=it.top && y<it.bottom})
        }
        tiles.forEach {assertTrue(it.pixelWidth<=516);assertTrue(it.pixelHeight<=516);assertTrue(it.sampleLeft>=0);assertTrue(it.sampleTop>=0)}
    }
    @Test fun hugeScreenDemandDegradesConsistentlyWithinAllocationCount() {
        val tiles=PdfTileGeometry.plan(Bounds(0f,0f,PAGE_WIDTH,PAGE_HEIGHT),200f,12)
        assertTrue(tiles.size<=12);assertEquals(1,tiles.map {it.level}.distinct().size)
    }
    @Test fun zoomHysteresisKeepsGridAcrossBoundaryJitterButNotRealZoom() {
        assertEquals(0,PdfTileGeometry.level(1.01f,0))
        assertEquals(1,PdfTileGeometry.level(0.99f,1))
        assertEquals(1,PdfTileGeometry.level(1.12f,0))
        assertEquals(0,PdfTileGeometry.level(0.89f,1))
        assertEquals(4,PdfTileGeometry.level(4f,0))
        val bounds=Bounds(0f,0f,200f,200f)
        assertEquals(PdfTileGeometry.plan(bounds,1f),PdfTileGeometry.plan(bounds,1.01f,previousLevel=0))
    }
    @Test fun hysteresisStillHonorsTileCountAndPageBounds() {
        val tiles=PdfTileGeometry.plan(Bounds(0f,0f,PAGE_WIDTH,PAGE_HEIGHT),4f,2,4)
        assertTrue(tiles.isNotEmpty());assertTrue(tiles.size<=2)
        assertTrue(tiles.all {it.level<4 && it.right<=PAGE_WIDTH*it.rasterScale+1 && it.bottom<=PAGE_HEIGHT*it.rasterScale+1})
    }
    @Test fun emptyIntersectionAndHalfOpenBoundary() {
        assertTrue(PdfTileGeometry.plan(Bounds(1100f,0f,1200f,10f),1f).isEmpty())
        val tiles=PdfTileGeometry.plan(Bounds(0f,0f,512f,512f),1f)
        assertEquals(1,tiles.size);assertEquals(0,tiles.single().column);assertEquals(0,tiles.single().row)
    }
}
