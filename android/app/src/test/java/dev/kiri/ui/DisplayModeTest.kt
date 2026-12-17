package dev.kiri.ui

import dev.kiri.protocol.FoldPosture
import dev.kiri.protocol.ResizeRequest
import dev.kiri.video.VideoSize
import org.junit.Assert.*
import org.junit.Test

class DisplayModeTest {
    @Test fun modeChangeProducesDistinctFullViewportRequests() {
        val mirror = ResizeRequest(1000, 2000, 200, 120, FoldPosture.UNFOLDED, mirror = true)
        val desktop = mirror.copy(mirror = false)
        assertNotEquals(mirror, desktop)
        assertEquals(1000, mirror.widthPx)
        assertEquals(2000, mirror.heightPx)
        assertEquals(mirror.widthPx, desktop.widthPx)
        assertEquals(mirror.heightPx, desktop.heightPx)
    }

    @Test fun mirroredLandscapeIsFittedInsidePortraitWithoutStretch() {
        assertEquals(VideoSize(1000, 563), VideoSize(1920, 1080).fit(VideoSize(1000, 2000)))
    }
}