package dev.kiri.protocol

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class VideoAssemblerTest {
    @Test fun foldStrideSurvivesAnyMissingSlice() {
        val width = 1152
        val parity = java.nio.ByteBuffer.allocate(width + 4).putInt(data.size).array()
        data.forEachIndexed { i, byte ->
            val offset = 4 + i % width
            parity[offset] = (parity[offset].toInt() xor byte.toInt()).toByte()
        }
        val wire = packets(12).mapIndexed { i, packet ->
            packet.copy(payload = if (i == 3) parity else data.copyOfRange(i * width, minOf(data.size, (i + 1) * width)))
        }
        for (lost in 0..3) {
            val assembler = VideoAssembler()
            val frames = wire.filterIndexed { i, _ -> i != lost }.reversed().mapNotNull(assembler::accept)
            assertArrayEquals(data, frames.single().bytes)
        }
    }
    private val data = ByteArray(3100) { it.toByte() }
    private fun packets(seq: Int) = KiriFec.sliceFrame(data, 3, 7, seq, 500L, true)

    @Test fun parityFirstAndLateDuplicatesDeliverExactlyOnce() {
        val assembler = VideoAssembler()
        val p = packets(10)
        val frames = listOf(3, 0, 0, 2, 1, 3, 0, 2).mapNotNull { assembler.accept(p[it]) }
        assertArrayEquals(data, frames.single().bytes)
        assertTrue(frames.single().recovered)
        assertEquals(3, frames.single().flags)
        assertEquals(1L, assembler.framesStarted)
    }

    @Test fun mismatchedSlicesAndTruncatedPacketsCannotCompleteAnIdr() {
        val assembler = VideoAssembler()
        val p = packets(11)
        assertNull(assembler.accept(p[0]))
        assertNull(assembler.accept(p[1].copy(layoutRev = 6)))
        assertNull(assembler.accept(p[1].copy(payload = byteArrayOf(1))))
        assertNull(assembler.accept(p[1].copy(sliceIdx = 3)))
        assertNull(assembler.accept(p[2]))
        assertArrayEquals(data, assembler.accept(p[1])!!.bytes)
        assertNull(assembler.accept(p[3]))
    }

    @Test fun lostAndStaleFramesCannotOverwriteNewerOutputAcrossWrap() {
        val assembler = VideoAssembler()
        assembler.accept(packets(-1).first())
        assertEquals(0, packets(0).mapNotNull(assembler::accept).single().seq)
        assertTrue(packets(-1).mapNotNull(assembler::accept).isEmpty())
        assertEquals(1, assembler.lost)
    }

    private fun sliceWithStride(frame: ByteArray, stride: Int, seq: Int, includeParity: Boolean = true): List<MediaPacket> {
        val total = maxOf(1, (frame.size + stride - 1) / stride)
        val out = ArrayList<MediaPacket>(total + if (includeParity && total >= 2) 1 else 0)
        val parity = if (includeParity && total >= 2) ByteBuffer.allocate(stride + 4).putInt(frame.size).array() else null
        for (i in 0 until total) {
            val start = i * stride
            val end = minOf(start + stride, frame.size)
            val chunk = frame.copyOfRange(start, end)
            if (parity != null) {
                for (j in chunk.indices) {
                    parity[4 + j] = (parity[4 + j].toInt() xor chunk[j].toInt()).toByte()
                }
            }
            out.add(MediaPacket(MediaKind.VIDEO_SLICE, MediaFlags.HEVC, 2, seq, i, total, seq * 8333L, chunk))
        }
        if (parity != null) {
            out.add(MediaPacket(MediaKind.VIDEO_FEC_PARITY, MediaFlags.HEVC, 2, seq, total, total, seq * 8333L, parity))
        }
        return out
    }

    @Test fun interleavedReorderedFramesPreserveNewerPendingAndCountLost() {
        val assembler = VideoAssembler()
        val f1 = ByteArray(4500) { (it * 3 + 1).toByte() }
        val f2 = ByteArray(4500) { (it * 5 + 2).toByte() }
        val f3 = ByteArray(4500) { (it * 7 + 3).toByte() }
        val p1 = KiriFec.sliceFrame(f1, MediaFlags.HEVC, 1, 100, 1000L, true)
        val p2 = KiriFec.sliceFrame(f2, MediaFlags.HEVC, 1, 101, 2000L, true)
        val p3 = KiriFec.sliceFrame(f3, MediaFlags.HEVC, 1, 102, 3000L, true)

        // Start seq 100, 101, 102 interleaved out-of-order.
        assertNull(assembler.accept(p1[0]))
        assertNull(assembler.accept(p3[2]))
        assertNull(assembler.accept(p2[3]))
        assertNull(assembler.accept(p3[0]))
        assertNull(assembler.accept(p2[1]))
        assertNull(assembler.accept(p2[0]))
        // Complete seq 101 via parity (missing slice 2); seq 100 must be pruned as lost, seq 102 must survive.
        val delivered2 = assembler.accept(p2[4])
        assertNotNull(delivered2)
        assertEquals(101, delivered2!!.seq)
        assertTrue(delivered2.recovered)
        assertArrayEquals(f2, delivered2.bytes)
        assertEquals(1, assembler.lost)

        // Late packets for pruned seq 100 are ignored.
        assertNull(assembler.accept(p1[1]))
        assertNull(assembler.accept(p1[2]))

        // Remaining slices complete seq 102 in reverse order.
        assertNull(assembler.accept(p3[3]))
        val delivered3 = assembler.accept(p3[1])
        assertNotNull(delivered3)
        assertEquals(102, delivered3!!.seq)
        assertFalse(delivered3.recovered)
        assertArrayEquals(f3, delivered3.bytes)
        assertEquals(1, assembler.lost)
        assertEquals(3L, assembler.framesStarted)
    }

    @Test fun pendingOverflowEvictsOldestInsertedFrame() {
        val assembler = VideoAssembler()
        val frames = (1..5).map { seq ->
            val payload = ByteArray(3000) { (it + seq).toByte() }
            payload to KiriFec.sliceFrame(payload, MediaFlags.HEVC, 1, seq, seq * 1000L, true)
        }
        // Insert first slice of seq 1..4 (fills pending window of 4), then seq 5 evicts seq 1.
        for ((_, pkts) in frames) {
            assertNull(assembler.accept(pkts[0]))
        }
        assertEquals(1, assembler.lost)
        assertEquals(5L, assembler.framesStarted)

        // seq 2 is still in pending and can complete cleanly without extra loss.
        val (f2, p2) = frames[1]
        assertNull(assembler.accept(p2[1]))
        val delivered = assembler.accept(p2[2])
        assertNotNull(delivered)
        assertEquals(2, delivered!!.seq)
        assertArrayEquals(f2, delivered.bytes)
        assertEquals(1, assembler.lost)
    }

    @Test fun duplicateSlicesBeforeCompletionDoNotCorruptReassembly() {
        val assembler = VideoAssembler()
        val frame = ByteArray(4100) { (it * 11 + 5).toByte() }
        val pkts = KiriFec.sliceFrame(frame, MediaFlags.HEVC, 1, 20, 9000L, true) // 4 data + 1 parity
        // Send heavy duplicates of slice 0, tail slice 3, and parity before final slice 1 arrives (slice 2 dropped).
        for (idx in listOf(0, 0, 3, 3, 4, 4, 0, 3)) {
            assertNull(assembler.accept(pkts[idx]))
        }
        val out = assembler.accept(pkts[1])
        assertNotNull(out)
        assertTrue(out!!.recovered)
        assertArrayEquals(frame, out.bytes)
        assertEquals(1L, assembler.framesStarted)
        assertEquals(0, assembler.lost)
    }

    @Test fun multiSliceLossCannotCompleteAndCountsAsLostWhenSuperseded() {
        val assembler = VideoAssembler()
        val f1 = ByteArray(5500) { (it * 7).toByte() }
        val f2 = ByteArray(2800) { (it * 9).toByte() }
        val p1 = KiriFec.sliceFrame(f1, MediaFlags.HEVC, 1, 50, 100L, true) // 5 data + 1 parity
        val p2 = KiriFec.sliceFrame(f2, MediaFlags.HEVC, 1, 51, 200L, true) // 3 data + 1 parity

        // Drop slices 1 and 3 from seq 50; even with parity, it must never emit.
        for (idx in listOf(0, 2, 4, 5)) {
            assertNull(assembler.accept(p1[idx]))
        }
        val delivered = p2.mapNotNull(assembler::accept).single()
        assertEquals(51, delivered.seq)
        assertArrayEquals(f2, delivered.bytes)
        assertEquals(1, assembler.lost)
    }

    @Test fun malformedParityDoesNotPoisonBucketForSubsequentRealSlice() {
        val assembler = VideoAssembler()
        val frame = ByteArray(3000) { (it * 13).toByte() }
        val pkts = KiriFec.sliceFrame(frame, MediaFlags.HEVC, 1, 60, 600L, true) // 3 data + 1 parity
        val badParity = pkts[3].copy(payload = ByteArray(KiriWire.MAX_UDP_SLICE_PAYLOAD + 4)) // origLen == 0

        assertNull(assembler.accept(pkts[0]))
        assertNull(assembler.accept(pkts[2]))
        assertNull(assembler.accept(badParity))
        val delivered = assembler.accept(pkts[1])
        assertNotNull(delivered)
        assertFalse(delivered!!.recovered)
        assertArrayEquals(frame, delivered.bytes)
    }

    @Test fun singleByteTailAndExactStrideTailRecoverForBothStrides() {
        for (stride in intArrayOf(1152, KiriWire.MAX_UDP_SLICE_PAYLOAD)) {
            for (frameLen in intArrayOf(stride * 2 + 1, stride * 3)) {
                val frame = ByteArray(frameLen) { ((it * 29 + 7) and 0xFF).toByte() }
                val wire = sliceWithStride(frame, stride, seq = 70 + frameLen)
                val dataCount = wire.size - 1
                for (dropIdx in 0 until dataCount) {
                    val assembler = VideoAssembler()
                    val delivered = wire.filterIndexed { i, _ -> i != dropIdx }
                        .reversed()
                        .mapNotNull(assembler::accept)
                        .single()
                    assertTrue("Expected FEC recovery for stride=$stride len=$frameLen drop=$dropIdx", delivered.recovered)
                    assertArrayEquals("Mismatch for stride=$stride len=$frameLen drop=$dropIdx", frame, delivered.bytes)
                }
            }
        }
    }

    @Test fun recoveryDoesNotMutateParityAndReturnsOwnedOutput() {
        val frame = ByteArray(8000) { (it * 37 + 11).toByte() }
        val packets = KiriFec.sliceFrame(frame, MediaFlags.HEVC, 1, 80, 100L, true)
        val parity = packets.last().payload
        val originalParity = parity.copyOf()
        for (missing in 0 until packets.lastIndex) {
            val assembler = VideoAssembler()
            val result = packets.filterIndexed { index, _ -> index != missing }
                .reversed().mapNotNull(assembler::accept).single()
            assertTrue(result.recovered)
            assertArrayEquals(frame, result.bytes)
            assertArrayEquals(originalParity, parity)
            result.bytes[0] = (result.bytes[0].toInt() xor 0xff).toByte()
            assertArrayEquals(originalParity, parity)
        }
    }

    @Test fun singleSliceFrameDeliversOwnedCopyAndRejectsOversizedTail() {
        val assembler = VideoAssembler()
        val payload = ByteArray(100) { it.toByte() }
        val single = MediaPacket(MediaKind.VIDEO_SLICE, MediaFlags.HEVC, 1, 1, 0, 1, 10L, payload)
        val delivered = assembler.accept(single)!!
        assertFalse(delivered.recovered)
        payload[0] = 0x7F
        assertEquals(0.toByte(), delivered.bytes[0])

        // Oversized tail (> 1152) must be rejected whether arriving before or after a 1152-stride slice.
        val a1 = VideoAssembler()
        val full1152 = MediaPacket(MediaKind.VIDEO_SLICE, MediaFlags.HEVC, 1, 2, 0, 2, 20L, ByteArray(1152))
        val badTail = MediaPacket(MediaKind.VIDEO_SLICE, MediaFlags.HEVC, 1, 2, 1, 2, 20L, ByteArray(1153))
        assertNull(a1.accept(full1152))
        assertNull(a1.accept(badTail))

        val a2 = VideoAssembler()
        assertNull(a2.accept(badTail))
        assertNull(a2.accept(full1152))
    }

    @Test fun layoutRevChangeResetsSequenceFloorAndDeliversRestartedFrames() {
        val assembler = VideoAssembler()
        val oldFrame = ByteArray(2800) { (it * 3).toByte() }
        val newFrame0 = ByteArray(2800) { (it * 5 + 1).toByte() }
        val newFrame1 = ByteArray(2800) { (it * 7 + 2).toByte() }

        val oldPkts = KiriFec.sliceFrame(oldFrame, MediaFlags.HEVC, layoutRev = 1, frameSeq = 500, timestampUs = 1000L, includeParity = true)
        val deliveredOld = oldPkts.mapNotNull(assembler::accept).single()
        assertEquals(1, deliveredOld.rev)
        assertEquals(500, deliveredOld.seq)

        // Host resets frame sequence back to 0 on layoutRev 2; must not drop as stale.
        val rev2Pkts0 = KiriFec.sliceFrame(newFrame0, MediaFlags.HEVC, layoutRev = 2, frameSeq = 0, timestampUs = 2000L, includeParity = true)
        val deliveredNew0 = rev2Pkts0.mapNotNull(assembler::accept).single()
        assertEquals(2, deliveredNew0.rev)
        assertEquals(0, deliveredNew0.seq)
        assertArrayEquals(newFrame0, deliveredNew0.bytes)

        val rev2Pkts1 = KiriFec.sliceFrame(newFrame1, MediaFlags.HEVC, layoutRev = 2, frameSeq = 1, timestampUs = 3000L, includeParity = true)
        val deliveredNew1 = rev2Pkts1.mapNotNull(assembler::accept).single()
        assertEquals(2, deliveredNew1.rev)
        assertEquals(1, deliveredNew1.seq)
        assertArrayEquals(newFrame1, deliveredNew1.bytes)
    }

    @Test fun stripedFecRecoversFiveLostSlicesAcrossFiveStripes() {
        // 40 slices (39 full * 1360 + 500 tail = 53540 bytes) -> 5 stripes of 8 slices each.
        val frameLen = 39 * KiriWire.MAX_UDP_SLICE_PAYLOAD + 500
        val frame = ByteArray(frameLen) { ((it * 31 + 17) and 0xFF).toByte() }
        val pkts = KiriFec.sliceFrame(frame, MediaFlags.HEVC or MediaFlags.KEYFRAME, 1, 900, 123_456L, true)

        val dataPkts = pkts.filter { it.kind == MediaKind.VIDEO_SLICE }
        val parityPkts = pkts.filter { it.kind == MediaKind.VIDEO_FEC_PARITY }
        assertEquals(40, dataPkts.size)
        assertEquals(5, parityPkts.size)
        assertEquals(listOf(41, 42, 43, 44, 45), parityPkts.map { it.sliceIdx })

        // Drop 1 slice from each of the 5 stripes (including the short tail slice 39 in stripe 4).
        val dropped = setOf(0, 11, 19, 28, 39)
        val wire = dataPkts.filter { it.sliceIdx !in dropped } + parityPkts

        val assembler = VideoAssembler()
        val delivered = wire.mapNotNull(assembler::accept).single()
        assertTrue(delivered.recovered)
        assertEquals(0, assembler.lost)
        assertArrayEquals(frame, delivered.bytes)
    }

    @Test fun outOfOrderStripedParityArrivingFirstRecoversWhenNeighborsArrive() {
        val frameLen = 40 * KiriWire.MAX_UDP_SLICE_PAYLOAD - 123
        val frame = ByteArray(frameLen) { ((it * 19 + 3) and 0xFF).toByte() }
        val pkts = KiriFec.sliceFrame(frame, MediaFlags.HEVC, 2, 901, 200_000L, true)

        val dataPkts = pkts.filter { it.kind == MediaKind.VIDEO_SLICE }
        val parityPkts = pkts.filter { it.kind == MediaKind.VIDEO_FEC_PARITY }
        assertEquals(40, dataPkts.size)
        assertEquals(5, parityPkts.size)

        // Deliver ALL 5 striped parity packets BEFORE any data slices, dropping 1 slice per stripe.
        val dropped = setOf(3, 8, 23, 30, 39)
        val wire = parityPkts + dataPkts.filter { it.sliceIdx !in dropped }.reversed()

        val assembler = VideoAssembler()
        val delivered = wire.mapNotNull(assembler::accept).single()
        assertTrue(delivered.recovered)
        assertEquals(0, assembler.lost)
        assertArrayEquals(frame, delivered.bytes)
    }

    @Test fun legacyWholeFrameParityStillWorksIdenticallyForSmallFrames() {
        val frame = ByteArray(10 * KiriWire.MAX_UDP_SLICE_PAYLOAD + 77) { ((it * 13 + 5) and 0xFF).toByte() }
        val pkts = KiriFec.sliceFrame(frame, MediaFlags.HEVC, 1, 902, 300_000L, true)
        assertEquals(12, pkts.size) // 11 data + 1 legacy parity
        assertEquals(MediaKind.VIDEO_FEC_PARITY, pkts.last().kind)
        assertEquals(11, pkts.last().sliceIdx)
        assertEquals(11, pkts.last().sliceCount)

        val assembler = VideoAssembler()
        val delivered = pkts.filterIndexed { i, _ -> i != 5 }.mapNotNull(assembler::accept).single()
        assertTrue(delivered.recovered)
        assertEquals(0, assembler.lost)
        assertArrayEquals(frame, delivered.bytes)
    }

    @Test fun staleLayoutRevPacketIsDroppedWithoutClearingPendingBuckets() {
        val assembler = VideoAssembler()
        val rev2Frame0 = ByteArray(2800) { (it * 3 + 1).toByte() }
        val rev2Frame1 = ByteArray(2800) { (it * 5 + 2).toByte() }
        val staleRev1Frame = ByteArray(2800) { (it * 7 + 3).toByte() }

        val rev2Pkts0 = KiriFec.sliceFrame(rev2Frame0, MediaFlags.HEVC, layoutRev = 2, frameSeq = 10, timestampUs = 1000L, includeParity = true)
        val delivered0 = rev2Pkts0.mapNotNull(assembler::accept).single()
        assertEquals(2, delivered0.rev)
        assertEquals(10, delivered0.seq)

        // Start assembling frame 11 on layoutRev 2.
        val rev2Pkts1 = KiriFec.sliceFrame(rev2Frame1, MediaFlags.HEVC, layoutRev = 2, frameSeq = 11, timestampUs = 2000L, includeParity = true)
        assertNull(assembler.accept(rev2Pkts1[0]))

        // Late packet from older layoutRev 1 arrives; must be dropped without wiping rev 2 pending bucket.
        val staleRev1Pkts = KiriFec.sliceFrame(staleRev1Frame, MediaFlags.HEVC, layoutRev = 1, frameSeq = 999, timestampUs = 500L, includeParity = true)
        for (pkt in staleRev1Pkts) {
            assertNull(assembler.accept(pkt))
        }

        // Remaining slices of rev 2 frame 11 must still complete cleanly.
        assertNull(assembler.accept(rev2Pkts1[1]))
        val delivered1 = assembler.accept(rev2Pkts1[2])
        assertNotNull(delivered1)
        assertEquals(2, delivered1!!.rev)
        assertEquals(11, delivered1.seq)
        assertArrayEquals(rev2Frame1, delivered1.bytes)
        assertEquals(0, assembler.lost)
    }

    @Test fun pendingOverflowEvictsLowestSeqNotOldestInserted() {
        val assembler = VideoAssembler()
        val frames = listOf(10, 8, 12, 9, 11).associateWith { seq ->
            val payload = ByteArray(3000) { (it + seq).toByte() }
            payload to KiriFec.sliceFrame(payload, MediaFlags.HEVC, 1, seq, seq * 1000L, true)
        }
        // Insert first slice out of order: 10, 8, 12, 9 (fills 4 buckets), then 11 must evict seq 8 (lowest seq), not seq 10.
        for (seq in listOf(10, 8, 12, 9, 11)) {
            assertNull(assembler.accept(frames.getValue(seq).second[0]))
        }
        assertEquals(1, assembler.lost)

        // seq 10 (oldest inserted, but not lowest seq) must still be present and complete cleanly.
        val (f10, p10) = frames.getValue(10)
        assertNull(assembler.accept(p10[1]))
        val delivered10 = assembler.accept(p10[2])
        assertNotNull(delivered10)
        assertEquals(10, delivered10!!.seq)
        assertArrayEquals(f10, delivered10.bytes)
        // Delivering seq 10 prunes lower seq 9 as lost (seq 8 was already evicted).
        assertEquals(2, assembler.lost)
    }
}