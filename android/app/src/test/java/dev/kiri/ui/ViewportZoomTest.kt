package dev.kiri.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewportZoomTest {

    @Test
    fun identityMapsCenteredLetterboxedSurfaceAccurately() {
        // 2000x2000 Fold viewport with a 2000x1200 (16:10-ish) Mac stream centered vertically (y in 400..1600)
        val t = ViewportTransform.Identity
        val (cx, cy) = t.viewportToNormalized(1000f, 1000f, 2000f, 2000f, 2000f, 1200f)
        assertEquals(0.5f, cx, 0.0001f)
        assertEquals(0.5f, cy, 0.0001f)

        val (tlx, tly) = t.viewportToNormalized(0f, 400f, 2000f, 2000f, 2000f, 1200f)
        assertEquals(0f, tlx, 0.0001f)
        assertEquals(0f, tly, 0.0001f)

        val (brx, bry) = t.viewportToNormalized(2000f, 1600f, 2000f, 2000f, 2000f, 1200f)
        assertEquals(1f, brx, 0.0001f)
        assertEquals(1f, bry, 0.0001f)
    }

    @Test
    fun zoomedAndPannedMapsExactMacCoordinate() {
        // Zoom 2x on 2000x2000 viewport with 2000x1200 content -> scaled content is 4000x2400
        // maxPanX = 1000, maxPanY = 200
        val zoomed = ViewportTransform(scale = 2f, panX = 1000f, panY = 200f)
            .clamp(2000f, 2000f, 2000f, 1200f)
        assertTrue(zoomed.isZoomed)
        assertEquals(1000f, zoomed.panX, 0.01f)
        assertEquals(200f, zoomed.panY, 0.01f)

        // Top-left corner of viewport now shows top-left corner (0, 0) of the Mac screen
        val (nx, ny) = zoomed.viewportToNormalized(0f, 0f, 2000f, 2000f, 2000f, 1200f)
        assertEquals(0f, nx, 0.001f)
        assertEquals(0f, ny, 0.001f)
    }

    @Test
    fun zoomClampsOutOfBoundsPan() {
        val clamped = ViewportTransform(scale = 2f, panX = 5000f, panY = -5000f)
            .clamp(2000f, 2000f, 2000f, 1200f)
        assertEquals(1000f, clamped.panX, 0.01f)
        assertEquals(-200f, clamped.panY, 0.01f)
    }

    @Test
    fun fillScaleRemovesLetterboxing() {
        val fill = ViewportTransform.fillScale(2000f, 2000f, 2000f, 1250f)
        assertEquals(1.6f, fill, 0.001f)
        assertFalse(ViewportTransform.Identity.isZoomed)
    }
}
