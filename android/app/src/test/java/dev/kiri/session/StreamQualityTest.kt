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
            mode = StreamQualityMode.CRISP,
            rttMs = 95f,
            wanConstrained = true
        )
        assertEquals(2448, req.widthPx)
        assertEquals(1588, req.heightPx)
        assertEquals(60, req.fps)
        assertTrue(req.mirror)
    }

    @Test fun autoUsesNativeOnLanAndCapsOnWanAndConstrained() {
        val lan = StreamAdaptation.effectiveResizeRequest(
            2448, 1588, 250, FoldPosture.UNFOLDED, true, StreamQualityMode.AUTO, rttMs = 12f, wanConstrained = false
        )
        assertEquals(2448, lan.widthPx)
        assertEquals(1588, lan.heightPx)
        assertEquals(120, lan.fps)

        val wan = StreamAdaptation.effectiveResizeRequest(
            2448, 1588, 250, FoldPosture.UNFOLDED, true, StreamQualityMode.AUTO, rttMs = 65f, wanConstrained = false
        )
        assertEquals(1600, wan.widthPx)
        assertEquals(0, wan.heightPx % 2)
        assertTrue(wan.heightPx in 1030..1044)
        assertEquals(60, wan.fps)

        val constrained = StreamAdaptation.effectiveResizeRequest(
            2448, 1588, 250, FoldPosture.UNFOLDED, true, StreamQualityMode.AUTO, rttMs = 65f, wanConstrained = true
        )
        assertEquals(1280, constrained.widthPx)
        assertEquals(0, constrained.heightPx % 2)
        assertEquals(60, constrained.fps)
    }

    @Test fun smoothAlwaysCapsLongEdgeTo1440() {
        val req = StreamAdaptation.effectiveResizeRequest(
            2176, 1812, 250, FoldPosture.UNFOLDED, false, StreamQualityMode.SMOOTH, rttMs = 5f, wanConstrained = false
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

    @Test fun lan120FpsUnlocksOnLowRttAndFallsBackTo60OnWanOrConstrained() {
        val autoLan = StreamAdaptation.effectiveResizeRequest(
            2448, 1588, 250, FoldPosture.UNFOLDED, true, StreamQualityMode.AUTO, rttMs = 4.5f, wanConstrained = false
        )
        assertEquals(120, autoLan.fps)

        val crispLan = StreamAdaptation.effectiveResizeRequest(
            2448, 1588, 250, FoldPosture.UNFOLDED, true, StreamQualityMode.CRISP, rttMs = 8.0f, wanConstrained = false
        )
        assertEquals(120, crispLan.fps)

        val unknownRtt = StreamAdaptation.effectiveResizeRequest(
            2448, 1588, 250, FoldPosture.UNFOLDED, true, StreamQualityMode.AUTO, rttMs = 0f, wanConstrained = false
        )
        assertEquals(60, unknownRtt.fps)

        val highRtt = StreamAdaptation.effectiveResizeRequest(
            2448, 1588, 250, FoldPosture.UNFOLDED, true, StreamQualityMode.AUTO, rttMs = 18f, wanConstrained = false
        )
        assertEquals(60, highRtt.fps)

        val constrainedLan = StreamAdaptation.effectiveResizeRequest(
            2448, 1588, 250, FoldPosture.UNFOLDED, true, StreamQualityMode.AUTO, rttMs = 4.5f, wanConstrained = true
        )
        assertEquals(60, constrainedLan.fps)

        val smoothLan = StreamAdaptation.effectiveResizeRequest(
            2448, 1588, 250, FoldPosture.UNFOLDED, true, StreamQualityMode.SMOOTH, rttMs = 4.5f, wanConstrained = false
        )
        assertEquals(60, smoothLan.fps)
    }
}
