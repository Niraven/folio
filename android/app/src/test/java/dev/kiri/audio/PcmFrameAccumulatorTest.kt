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
        val frame = PcmFrameAccumulator(320)
        frame.samples.fill(0x1234, 0, 50)
        assertFalse(frame.advance(50))
        frame.samples.fill(-2, frame.filled, frame.filled + 270)
        assertTrue(frame.advance(270))
        assertEquals(0, frame.remaining)
        val payload = requireNotNull(frame.encode())
        assertEquals(KiriAudio.FRAME_BYTES, payload.size)
        assertArrayEquals(byteArrayOf(0x34, 0x12, -2, -1), payload.copyOfRange(98, 102))
        frame.reset()
        assertEquals(320, frame.remaining)
        assertTrue(frame.advance(320))
    }

    @Test fun onlyTwoSecondsOfDigitalZerosStopCapture() {
        val frame = PcmFrameAccumulator(320)
        fun next(sample: Short): ByteArray? {
            frame.samples[0] = sample
            assertTrue(frame.advance(320))
            return frame.encode().also { frame.reset() }
        }
        val silentFrames = 2_000 / KiriAudio.FRAME_MS
        repeat(silentFrames - 1) { assertNotNull(next(0)) }
        assertNotNull(next(1)) // No level threshold: even the quietest sample clears the count.
        repeat(silentFrames - 1) { assertNotNull(next(0)) }
        assertNull(next(0))
    }
}