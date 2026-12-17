package dev.kiri.session

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoRecoveryCounterTest {
    @Test fun `recovery updates are counted without changing telemetry until published`() {
        val counter = VideoRecoveryCounter()
        val original = SessionTelemetry(connected = true, lostFrames = 3, activeLayoutRev = 7,
            decodedLayoutRev = 7, renderedFrames = 12, micTransmitting = true)
        repeat(60) { counter.record() }
        assertEquals(0, original.fecRecoveredFrames)
        val published = counter.publish(original)
        assertEquals(original.copy(fecRecoveredFrames = 60), published)
        counter.record()
        assertEquals(61, counter.publish(published).fecRecoveredFrames)
        assertEquals(0, VideoRecoveryCounter().publish(published).fecRecoveredFrames)
    }
}