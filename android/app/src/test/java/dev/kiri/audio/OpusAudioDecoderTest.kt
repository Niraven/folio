package dev.kiri.audio

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteOrder

class OpusAudioDecoderTest {

    @Test
    fun opusHeadMatchesRfc7845SpecFor48kMono() {
        val head = OpusCsd.buildOpusHead()
        assertEquals(19, head.size)

        // Bytes 0..7: "OpusHead"
        assertEquals("OpusHead", String(head, 0, 8, Charsets.US_ASCII))
        // Byte 8: version = 1
        assertEquals(1.toByte(), head[8])
        // Byte 9: channels = 1
        assertEquals(1.toByte(), head[9])
        // Bytes 10..11: pre-skip = 312 little-endian (0x0138 -> 0x38, 0x01)
        assertEquals(0x38.toByte(), head[10])
        assertEquals(0x01.toByte(), head[11])
        // Bytes 12..15: sample rate = 48000 little-endian (0x0000BB80 -> 0x80, 0xBB, 0x00, 0x00)
        assertEquals(0x80.toByte(), head[12])
        assertEquals(0xBB.toByte(), head[13])
        assertEquals(0x00.toByte(), head[14])
        assertEquals(0x00.toByte(), head[15])
        // Bytes 16..17: output gain = 0
        assertEquals(0x00.toByte(), head[16])
        assertEquals(0x00.toByte(), head[17])
        // Byte 18: channel mapping family = 0
        assertEquals(0x00.toByte(), head[18])
    }

    @Test
    fun csdTimingBuffersAre8ByteLittleEndian() {
        val preSkipBuf = OpusCsd.buildPreSkipNsBuffer()
        assertEquals(8, preSkipBuf.remaining())
        assertEquals(ByteOrder.LITTLE_ENDIAN, preSkipBuf.order())
        assertEquals(6_500_000L, preSkipBuf.long)

        val seekPrerollBuf = OpusCsd.buildSeekPrerollNsBuffer()
        assertEquals(8, seekPrerollBuf.remaining())
        assertEquals(ByteOrder.LITTLE_ENDIAN, seekPrerollBuf.order())
        assertEquals(80_000_000L, seekPrerollBuf.long)
    }

    @Test
    fun emitPcmChunksSlices20msFrameIntoTwo10msPcmPackets() {
        // 20 ms @ 48 kHz mono PCM16 = 960 samples = 1920 bytes
        val pcm = ByteArray(1920) { (it and 0xFF).toByte() }
        val emitted = mutableListOf<Pair<ByteArray, Long>>()

        val lastTs = OpusCsd.emitPcmChunks(
            pcm = pcm,
            baseTimestampUs = 100_000L,
            lastTimestampUs = Long.MIN_VALUE
        ) { chunk, ts ->
            emitted.add(chunk to ts)
        }

        assertEquals(2, emitted.size)
        assertEquals(PcmDownlinkFormat.MAX_PACKET_BYTES, emitted[0].first.size)
        assertEquals(PcmDownlinkFormat.MAX_PACKET_BYTES, emitted[1].first.size)
        assertArrayEquals(pcm.copyOfRange(0, 960), emitted[0].first)
        assertArrayEquals(pcm.copyOfRange(960, 1920), emitted[1].first)
        assertEquals(100_000L, emitted[0].second)
        assertEquals(110_000L, emitted[1].second)
        assertEquals(110_000L, lastTs)
    }

    @Test
    fun emitPcmChunksEnforcesStrictlyIncreasingTimestampsAndEvenByteAlignment() {
        // 1001 bytes -> 1000 usable bytes -> 960 B + 40 B chunks
        val pcm = ByteArray(1001) { 0x2A }
        val timestamps = mutableListOf<Long>()
        val sizes = mutableListOf<Int>()

        val lastTs = OpusCsd.emitPcmChunks(
            pcm = pcm,
            baseTimestampUs = 50_000L, // intentionally older than lastTimestampUs
            lastTimestampUs = 60_000L
        ) { chunk, ts ->
            sizes.add(chunk.size)
            timestamps.add(ts)
        }

        assertEquals(listOf(960, 40), sizes)
        assertEquals(listOf(60_001L, 60_002L), timestamps)
        assertEquals(60_002L, lastTs)
    }

    @Test
    fun emitPcmChunksIgnoresEmptyOrSubSampleBuffers() {
        var calls = 0
        val last = OpusCsd.emitPcmChunks(
            pcm = byteArrayOf(0x01),
            baseTimestampUs = 1_000L,
            lastTimestampUs = 500L
        ) { _, _ -> calls++ }

        assertEquals(0, calls)
        assertEquals(500L, last)
    }
}
