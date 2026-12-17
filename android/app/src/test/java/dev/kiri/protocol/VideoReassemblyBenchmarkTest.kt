package dev.kiri.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test


/**
 * Deterministic JVM benchmark for the UDP video reassembly hot path.
 * Uses only existing public APIs so it can be run verbatim before and after optimization.
 */
class VideoReassemblyBenchmarkTest {
    private val framePayload = ByteArray(24_000) { i -> ((i * 31 + 17) and 0xFF).toByte() }
    private val expectedChecksumPerFrame =
        framePayload.size.toLong() + (framePayload[0].toInt() and 0xFF) + (framePayload[framePayload.lastIndex].toInt() and 0xFF)

    @Test
    fun benchmarkReassemblyHotPaths() {
        val warmupFrames = 2_000
        val measureFrames = 10_000

        // Pre-build a deterministic template of packets for a 24 KB frame (18 data slices + 1 XOR parity).
        val template = KiriFec.sliceFrame(
            frameData = framePayload,
            flags = MediaFlags.HEVC,
            layoutRev = 1,
            frameSeq = 0,
            timestampUs = 0L,
            includeParity = true
        )
        val dataCount = template.size - 1
        val encodedTemplate = Array(template.size) { i -> template[i].encode() }

        runScenario(
            name = "assemble_in_order_no_loss",
            warmupFrames = warmupFrames,
            measureFrames = measureFrames
        ) { frames ->
            val assembler = VideoAssembler()
            var delivered = 0
            var checksum = 0L
            for (seq in 1..frames) {
                val ts = seq * 8333L
                for (i in 0 until dataCount) {
                    val base = template[i]
                    val pkt = MediaPacket(base.kind, base.flags, base.layoutRev, seq, base.sliceIdx, base.sliceCount, ts, base.payload)
                    val out = assembler.accept(pkt)
                    if (out != null) {
                        delivered++
                        checksum += out.bytes.size.toLong() + (out.bytes[0].toInt() and 0xFF) + (out.bytes[out.bytes.lastIndex].toInt() and 0xFF)
                    }
                }
            }
            assertEquals(frames, delivered)
            assertEquals(frames * expectedChecksumPerFrame, checksum)
            checksum
        }

        runScenario(
            name = "assemble_reorder_dup_fec_drop1",
            warmupFrames = warmupFrames,
            measureFrames = measureFrames
        ) { frames ->
            val assembler = VideoAssembler()
            var delivered = 0
            var recovered = 0
            var checksum = 0L
            // Deterministic order: parity first, reverse tail/body, plus one duplicate slice.
            for (seq in 1..frames) {
                val ts = seq * 8333L
                val dropIdx = seq % dataCount
                val dupIdx = (dropIdx + 1) % dataCount
                // Parity arrives first
                val parityBase = template[dataCount]
                assembler.accept(
                    MediaPacket(parityBase.kind, parityBase.flags, parityBase.layoutRev, seq, parityBase.sliceIdx, parityBase.sliceCount, ts, parityBase.payload)
                )
                // Duplicate arrives early
                val dupBase = template[dupIdx]
                assembler.accept(
                    MediaPacket(dupBase.kind, dupBase.flags, dupBase.layoutRev, seq, dupBase.sliceIdx, dupBase.sliceCount, ts, dupBase.payload)
                )
                // Remaining slices arrive in reverse order
                for (i in dataCount - 1 downTo 0) {
                    if (i == dropIdx) continue
                    val base = template[i]
                    val pkt = MediaPacket(base.kind, base.flags, base.layoutRev, seq, base.sliceIdx, base.sliceCount, ts, base.payload)
                    val out = assembler.accept(pkt)
                    if (out != null) {
                        delivered++
                        if (out.recovered) recovered++
                        checksum += out.bytes.size.toLong() + (out.bytes[0].toInt() and 0xFF) + (out.bytes[out.bytes.lastIndex].toInt() and 0xFF)
                    }
                }
            }
            assertEquals(frames, delivered)
            assertEquals(frames, recovered)
            assertEquals(frames * expectedChecksumPerFrame, checksum)
            checksum
        }

        runScenario(
            name = "wire_decode_and_assemble_fec_drop1",
            warmupFrames = warmupFrames,
            measureFrames = measureFrames
        ) { frames ->
            val assembler = VideoAssembler()
            var delivered = 0
            var checksum = 0L
            val wireBuf = encodedTemplate.map { it.copyOf() }
            for (seq in 1..frames) {
                val dropIdx = seq % dataCount
                for (i in wireBuf.indices) {
                    if (i == dropIdx) continue
                    val raw = wireBuf[i]
                    // Patch frameSeq (bytes 10..13 BE) deterministically in-place to avoid re-encoding overhead.
                    raw[10] = (seq ushr 24).toByte()
                    raw[11] = (seq ushr 16).toByte()
                    raw[12] = (seq ushr 8).toByte()
                    raw[13] = seq.toByte()
                    val pkt = MediaPacket.decode(raw, raw.size)!!
                    val out = assembler.accept(pkt)
                    if (out != null) {
                        delivered++
                        checksum += out.bytes.size.toLong() + (out.bytes[0].toInt() and 0xFF) + (out.bytes[out.bytes.lastIndex].toInt() and 0xFF)
                    }
                }
            }
            assertEquals(frames, delivered)
            assertEquals(frames * expectedChecksumPerFrame, checksum)
            checksum
        }
    }

    private fun runScenario(name: String, warmupFrames: Int, measureFrames: Int, body: (Int) -> Long) {
        val warmChecksum = body(warmupFrames)
        assertTrue(warmChecksum > 0L)

        val allocBefore = currentThreadAllocatedBytes()
        val startNs = System.nanoTime()
        val checksum = body(measureFrames)
        val elapsedNs = System.nanoTime() - startNs
        val allocAfter = currentThreadAllocatedBytes()

        val totalMs = elapsedNs / 1_000_000.0
        val usPerFrame = elapsedNs / (measureFrames * 1_000.0)
        val allocPerFrame = if (allocBefore >= 0L && allocAfter >= allocBefore) {
            (allocAfter - allocBefore) / measureFrames
        } else {
            -1L
        }
        println(
            String.format(
                "[KiriReassemblyBench] %-36s totalMs=%8.2f us/frame=%7.3f allocBytes/frame=%7d checksum=%d",
                name, totalMs, usPerFrame, allocPerFrame, checksum
            )
        )
    }

    private fun currentThreadAllocatedBytes(): Long = try {
        val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        val iface = Class.forName("com.sun.management.ThreadMXBean")
        if (iface.isInstance(bean)) {
            val method = iface.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
            method.invoke(bean, Thread.currentThread().id) as Long
        } else {
            -1L
        }
    } catch (_: Throwable) {
        -1L
    }
}