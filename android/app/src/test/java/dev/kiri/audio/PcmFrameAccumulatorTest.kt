package dev.kiri.audio

import dev.kiri.session.KiriAudio
import org.junit.Assert.*
import org.junit.Test

class PcmFrameAccumulatorTest {
    @Test fun partialFrameExpiresAndResetClearsItsAge() {
        val frame = PcmFrameAccumulator(640)
        assertFalse(frame.advance(100, 1_000L))
        assertFalse(frame.isStale(40_000_999L, 40_000_000L))
        assertTrue(frame.isStale(40_001_000L, 40_000_000L))
        frame.reset()
        assertFalse(frame.isStale(999_000_000L, 40_000_000L))
        assertFalse(frame.advance(10, 999_000_000L))
        assertFalse(frame.isStale(999_000_001L, 40_000_000L))
    }
    @Test fun partialReadsProduceOnlyWholeTwentyMillisecondFrames() {
        assertEquals(640, KiriAudio.FRAME_BYTES)
        val frame = PcmFrameAccumulator(KiriAudio.FRAME_BYTES)
        frame.buffer.fill(1, 0, 100)
        assertFalse(frame.advance(100))
        frame.buffer.fill(2, frame.filled, frame.filled + 540)
        assertTrue(frame.advance(540))
        assertEquals(0, frame.remaining)
        assertEquals(1, frame.buffer[99].toInt())
        assertEquals(2, frame.buffer[100].toInt())
        frame.reset()
        assertEquals(640, frame.remaining)
        assertTrue(frame.advance(640))
    }
}