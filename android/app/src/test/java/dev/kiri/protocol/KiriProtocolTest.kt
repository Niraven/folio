package dev.kiri.protocol

import org.junit.Assert.*
import org.junit.Test

class KiriProtocolTest {
    @Test
    fun malformedParityCannotAllocateOrEmitAnInvalidTail() {
        val parity = ByteArray(1364)
        val slices = mapOf(0 to ByteArray(1360))
        assertNull(KiriFec.reassemble(slices, parity, 2))
        parity[0] = -1
        assertNull(KiriFec.reassemble(slices, parity, 2))
    }

    @Test
    fun controlFrameRoundTripMatchesSwiftWireLayout() {
        val req = ResizeRequest(1840, 1684, 250, 120, FoldPosture.FLEX_LAPTOP)
        val frame = ControlFrame(ControlType.RESIZE_DISPLAY, flags = 1, layoutRev = 7, seq = 42, payload = req.encode())
        val wire = frame.encode()
        assertEquals(KiriWire.CONTROL_HEADER_SIZE + 9, wire.size)

        val (decoded, consumed) = ControlFrame.decode(wire)!!
        assertEquals(wire.size, consumed)
        assertEquals(frame, decoded)
    }

    @Test
    fun clipboardSyncFrameRoundTripPreservesUtf8AndFlags() {
        val text = "Hello Mac clipboard — 日本語 🚀"
        val push = ControlFrame(
            ControlType.CLIPBOARD_SYNC,
            flags = 0,
            layoutRev = 4,
            seq = 12,
            payload = text.toByteArray(Charsets.UTF_8)
        )
        val pushWire = push.encode()
        assertEquals(0x50.toByte(), pushWire[4])
        val (decodedPush, pushConsumed) = ControlFrame.decode(pushWire)!!
        assertEquals(pushWire.size, pushConsumed)
        assertEquals(push, decodedPush)
        assertEquals(text, String(decodedPush.payload, Charsets.UTF_8))

        val pull = ControlFrame(ControlType.CLIPBOARD_SYNC, flags = 1, layoutRev = 4, seq = 13)
        val pullWire = pull.encode()
        val (decodedPull, pullConsumed) = ControlFrame.decode(pullWire)!!
        assertEquals(pullWire.size, pullConsumed)
        assertEquals(pull, decodedPull)
        assertEquals(1.toByte(), decodedPull.flags)
        assertEquals(0, decodedPull.payload.size)
    }

    @Test
    fun fecRecoversAnySingleDroppedSliceIncludingShortTail() {
        val original = ByteArray(9500) { i -> ((i * 31 + 17) and 0xFF).toByte() }
        val packets = KiriFec.sliceFrame(
            frameData = original,
            flags = MediaFlags.HEVC or MediaFlags.KEYFRAME,
            layoutRev = 3,
            frameSeq = 99,
            timestampUs = 123_456_789L,
            includeParity = true
        )
        assertEquals(8, packets.size) // 7 data + 1 XOR parity

        for (dropIdx in 0 until 7) {
            val slices = HashMap<Int, ByteArray>()
            var parity: ByteArray? = null
            for (pkt in packets) {
                val dec = MediaPacket.decode(pkt.encode())!!
                if (dec.kind == MediaKind.VIDEO_FEC_PARITY) {
                    parity = dec.payload
                } else if (dec.sliceIdx != dropIdx) {
                    slices[dec.sliceIdx] = dec.payload
                }
            }
            val recovered = KiriFec.reassemble(slices, parity, 7)
            assertArrayEquals("Failed to recover dropped slice $dropIdx", original, recovered)
        }
    }

    @Test
    fun fecBenchmark1000FramesUnderBudget() {
        val frame = ByteArray(14_000) { i -> (i * 13).toByte() }
        val startNs = System.nanoTime()
        for (seq in 0 until 1000) {
            val pkts = KiriFec.sliceFrame(frame, MediaFlags.HEVC, 1, seq, seq * 8333L, includeParity = true)
            val slices = HashMap<Int, ByteArray>(pkts.size)
            var parity: ByteArray? = null
            for (p in pkts) {
                if (p.kind == MediaKind.VIDEO_FEC_PARITY) parity = p.payload
                else if (p.sliceIdx != 2) slices[p.sliceIdx] = p.payload // simulate 1 dropped packet EVERY frame
            }
            val out = KiriFec.reassemble(slices, parity, pkts.size - 1)
            assertNotNull(out)
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        println(String.format("[KiriAndroidBench] 1000x 14KB HEVC FEC slice+recover: %.2f ms (%.3f ms/frame)", elapsedMs, elapsedMs / 1000.0))
        assertTrue("FEC overhead too high: $elapsedMs ms", elapsedMs < 500.0)
    }
}