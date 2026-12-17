package dev.kiri.video

import org.junit.Assert.*
import org.junit.Test

class VideoGeometryTest {
    @Test fun inclusiveDecoderCropFitsFoldWithoutChangingItsViewport() {
        val crop = visibleSize(1856, 1696, 8, 4, 1847, 1687)
        assertEquals(VideoSize(1840, 1684), crop)
        val viewport = VideoSize(2448, 1704)
        assertEquals(VideoSize(1862, 1704), crop!!.fit(viewport))
        assertEquals(viewport, VideoSize(2448, 1704).fit(viewport))
        assertEquals(VideoSize(1000, 563), VideoSize(1920, 1080).fit(VideoSize(1000, 2000)))
    }

    @Test fun malformedOrMissingCropFallsBackToValidCodedDimensions() {
        assertEquals(VideoSize(720, 480), visibleSize(720, 480, 4, 0, 2, 479))
        assertNull(visibleSize(0, 0))
    }

    @Test fun asymmetricHingeExcludesBothInsetsAndTheWholeGap() {
        assertEquals(Panes(730, 770), panes(1600, 50, 780, 820))
        assertEquals(Panes(750, 750), panes(1600, 50, 800, 800))
        assertEquals(Panes(1600, 1600), panes(1600, 50, 20, 25))
    }
}