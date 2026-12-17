package dev.kiri.session

import org.junit.Assert.*
import org.junit.Test

class SkydiveRequestTest {
    @Test fun waitsForRouteAndCommitsOnlyOnce() {
        val gate = SkydiveRequest()
        assertTrue(gate.tap(0, 8, false))
        assertEquals(SkydiveRequest.Result.WAIT, gate.poll(100_000_000, 8, true, false))
        assertEquals(SkydiveRequest.Result.FIRE, gate.poll(110_000_000, 8, true, true))
        assertEquals(SkydiveRequest.Result.DROP, gate.poll(120_000_000, 8, true, true))
        assertFalse(gate.tap(130_000_000, 8, true))
    }

    @Test fun invalidationAndDoubleTapCannotLeaveAQueuedShortcut() {
        val gate = SkydiveRequest()
        gate.tap(0, 8, false)
        gate.cancel()
        assertEquals(SkydiveRequest.Result.DROP, gate.poll(1, 8, true, true))
        gate.tap(400_000_000, 8, false)
        assertFalse(gate.tap(800_000_000, 8, false))
        assertEquals(SkydiveRequest.Result.DROP, gate.poll(810_000_000, 8, true, true))
        gate.tap(1_200_000_000, 8, false)
        assertEquals(SkydiveRequest.Result.DROP, gate.poll(1_210_000_000, 9, true, true))
        assertEquals(SkydiveRequest.Result.DROP, gate.poll(1_220_000_000, 8, true, true))
    }

    @Test fun expiredOrPreviouslyRoutedRequestDoesNotWaitForAnotherAck() {
        val gate = SkydiveRequest()
        gate.tap(0, 8, false)
        assertEquals(SkydiveRequest.Result.DROP, gate.poll(2_000_000_000, 8, true, true))
        gate.tap(3_000_000_000, 8, true)
        assertEquals(SkydiveRequest.Result.DROP, gate.poll(3_010_000_000, 8, true, false))
        assertEquals(SkydiveRequest.Result.DROP, gate.poll(3_020_000_000, 8, true, true))
    }
}
