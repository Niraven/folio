package dev.kiri.session

import dev.kiri.protocol.FoldPosture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamQualityTest {
    @Test fun crispAlwaysKeepsNativeResolutionAt60Fps() {
        val req = StreamAdaptation.effectiveResizeRequest(
            viewportWidth = 2448,
            viewportHeight = 1588,
            scaleX100 = 250,
            posture = FoldPosture.UNFOLDED,
            mirror = true,
            mode = StreamQualityMode.CRISP
        )
        assertEquals(2448, req.widthPx)
        assertEquals(1588, req.heightPx)
        assertEquals(60, req.fps)
        assertTrue(req.mirror)
    }

    @Test fun autoCapsLongEdgeTo1920WithoutFlapping() {
        val req = StreamAdaptation.effectiveResizeRequest(
            2448, 1588, 250, FoldPosture.UNFOLDED, true, StreamQualityMode.AUTO
        )
        assertEquals(1920, req.widthPx)
        assertEquals(0, req.heightPx % 2)
        assertTrue(req.heightPx in 1240..1250)
        assertEquals(60, req.fps)
    }

    @Test fun smoothAlwaysCapsLongEdgeTo1440At60Fps() {
        val req = StreamAdaptation.effectiveResizeRequest(
            2176, 1812, 250, FoldPosture.UNFOLDED, false, StreamQualityMode.SMOOTH
        )
        assertEquals(1440, req.widthPx)
        assertEquals(0, req.heightPx % 2)
        assertEquals(60, req.fps)
    }

    @Test fun idrCooldownScalesWithWanRttAndClamps() {
        assertEquals(450L, StreamAdaptation.lossIdrCooldownMs(0f))
        assertEquals(450L, StreamAdaptation.lossIdrCooldownMs(15f))
        assertEquals(450L, StreamAdaptation.lossIdrCooldownMs(100f))
        assertEquals(700L, StreamAdaptation.lossIdrCooldownMs(200f))
        assertEquals(1500L, StreamAdaptation.lossIdrCooldownMs(900f))
    }
}
