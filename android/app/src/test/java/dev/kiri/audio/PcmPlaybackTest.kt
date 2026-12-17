package dev.kiri.audio

import dev.kiri.protocol.MediaKind
import dev.kiri.protocol.MediaPacket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * JVM coverage for the bounded `AUDIO_DOWN` playback queue: wire bounds, monotonic timestamps,
 * drop-oldest overflow, thread-safe mute/stop, and writer resilience.
 */
class PcmPlaybackTest {

    // ---- wire format -------------------------------------------------------

    @Test
    fun downlinkFormatMatchesHostContract() {
        assertEquals(48_000, PcmDownlinkFormat.SAMPLE_RATE)
        assertEquals(1, PcmDownlinkFormat.CHANNEL_COUNT)
        assertEquals(2, PcmDownlinkFormat.BYTES_PER_SAMPLE)
        assertEquals(480, PcmDownlinkFormat.SAMPLES_PER_PACKET)
        assertEquals(960, PcmDownlinkFormat.MAX_PACKET_BYTES)
        assertEquals(10, PcmDownlinkFormat.PACKET_MS)
    }

    // ---- happy path --------------------------------------------------------

    @Test
    fun writesAcceptedFramesVerbatimInOrder() {
        val sink = RecordingSink()
        val playback = PcmPlayback(sink)
        try {
            val first = pcmFrame(1)
            val second = pcmFrame(2, size = 480)
            assertEquals(PcmAcceptance.QUEUED, playback.submit(first, 1_000_000))
            assertEquals(PcmAcceptance.QUEUED, playback.submit(second, 1_010_000))

            awaitUntil("both frames reach the sink") { sink.payloads.size == 2 }
            assertArrayEquals2(first, sink.payloads[0])
            assertArrayEquals2(second, sink.payloads[1])

            val stats = playback.snapshot()
            assertEquals(2L, stats.accepted)
            assertEquals(2L, stats.writtenPackets)
            assertEquals(first.size + second.size, stats.writtenBytes.toInt())
            assertEquals(0, stats.queuedPackets)
            assertEquals(0L, stats.droppedOverflow)
            assertEquals(0, sink.discards.get())
            assertFalse(stats.muted)
            assertFalse(stats.stopped)
        } finally {
            playback.stop()
        }
    }

    @Test
    fun submitRejectsNonAudioDownMediaKinds() {
        val sink = RecordingSink()
        val playback = PcmPlayback(sink)
        try {
            val video = MediaPacket(MediaKind.VIDEO_SLICE, 0, 0, 1, 0, 1, 5_000, pcmFrame(9))
            assertEquals(PcmAcceptance.REJECTED_INVALID, playback.submit(video))

            val audioFrame = pcmFrame(3)
            val audio = MediaPacket(MediaKind.AUDIO_DOWN, 0, 0, 1, 0, 1, 6_000, audioFrame)
            assertEquals(PcmAcceptance.QUEUED, playback.submit(audio))

            awaitUntil("AUDIO_DOWN packet is played") { sink.payloads.size == 1 }
            assertArrayEquals2(audioFrame, sink.payloads[0])
            assertEquals(1L, playback.snapshot().rejectedInvalid)
        } finally {
            playback.stop()
        }
    }

    // ---- validation --------------------------------------------------------

    @Test
    fun rejectsEmptyOddAndOversizedPayloads() {
        val sink = RecordingSink()
        val playback = PcmPlayback(sink)
        try {
            assertEquals(PcmAcceptance.REJECTED_INVALID, playback.submit(ByteArray(0), 10))
            assertEquals(PcmAcceptance.REJECTED_INVALID, playback.submit(ByteArray(961), 11))
            assertEquals(PcmAcceptance.REJECTED_INVALID, playback.submit(ByteArray(962), 12))
            assertEquals(PcmAcceptance.REJECTED_INVALID, playback.submit(ByteArray(2_000), 13))
            assertEquals(4L, playback.snapshot().rejectedInvalid)

            // The 480-sample ceiling is inclusive; a shorter even frame is still valid PCM.
            assertEquals(
                PcmAcceptance.QUEUED,
                playback.submit(ByteArray(PcmDownlinkFormat.MAX_PACKET_BYTES), 14)
            )
            assertEquals(PcmAcceptance.QUEUED, playback.submit(ByteArray(958), 15))

            awaitUntil("valid frames still play after rejects") { sink.payloads.size == 2 }
            assertEquals(960, sink.payloads[0].size)
            assertEquals(958, sink.payloads[1].size)
        } finally {
            playback.stop()
        }
    }

    // ---- monotonic timestamps ---------------------------------------------

    @Test
    fun rejectsDuplicateAndBackwardsTimestamps() {
        val sink = RecordingSink()
        val playback = PcmPlayback(sink)
        try {
            assertEquals(PcmAcceptance.QUEUED, playback.submit(pcmFrame(1), 2_000_000))
            assertEquals(PcmAcceptance.REJECTED_STALE, playback.submit(pcmFrame(2), 2_000_000))
            assertEquals(PcmAcceptance.REJECTED_STALE, playback.submit(pcmFrame(3), 1_999_999))
            assertEquals(PcmAcceptance.QUEUED, playback.submit(pcmFrame(4), 2_000_001))

            val stats = playback.snapshot()
            assertEquals(2L, stats.rejectedStale)
            assertEquals(2L, stats.accepted)
            awaitUntil("only monotonic frames are played") { sink.payloads.size == 2 }
            assertEquals(1, indexOf(sink.payloads[0]))
            assertEquals(4, indexOf(sink.payloads[1]))
        } finally {
            playback.stop()
        }
    }

    @Test
    fun resetTimelineAcceptsRestartedHostClock() {
        val sink = RecordingSink()
        val playback = PcmPlayback(sink)
        try {
            assertEquals(PcmAcceptance.QUEUED, playback.submit(pcmFrame(1), 5_000_000))
            assertEquals(PcmAcceptance.REJECTED_STALE, playback.submit(pcmFrame(2), 1_000))
            playback.resetTimeline()
            assertEquals(PcmAcceptance.QUEUED, playback.submit(pcmFrame(3), 1_000))
            assertEquals(1L, playback.snapshot().rejectedStale)
        } finally {
            playback.stop()
        }
    }

    // ---- bounded queue -----------------------------------------------------

    @Test
    fun boundedQueueDropsOldestSoLatencyStaysBounded() {
        val sink = RecordingSink(blockFirstWrite = true)
        val playback = PcmPlayback(sink, capacityPackets = 4)
        try {
            assertEquals(PcmAcceptance.QUEUED, playback.submit(pcmFrame(0), 1_000_000))
            assertTrue("writer never entered write()", sink.awaitFirstWrite())

            // Frame 0 is in flight; six more arrive for a queue that holds four.
            for (i in 1..6) {
                assertEquals(PcmAcceptance.QUEUED, playback.submit(pcmFrame(i), 1_000_000L + i))
            }
            assertEquals(4, playback.pendingPackets)
            assertEquals(2L, playback.snapshot().droppedOverflow)

            sink.releaseFirstWrite()
            awaitUntil("inflight frame plus four queued frames are written") {
                sink.payloads.size == 5 && playback.pendingPackets == 0
            }

            // Freshest audio wins: the two oldest queued frames (1, 2) were dropped, never reordered.
            assertEquals(listOf(0, 3, 4, 5, 6), sink.payloads.map { indexOf(it) })
        } finally {
            playback.stop()
        }
    }

    @Test
    fun queueNeverExceedsCapacityUnderBurst() {
        val sink = RecordingSink(blockFirstWrite = true)
        val playback = PcmPlayback(sink, capacityPackets = 4)
        try {
            assertEquals(PcmAcceptance.QUEUED, playback.submit(pcmFrame(0), 1_000_000))
            assertTrue(sink.awaitFirstWrite())

            for (i in 1..100) {
                assertEquals(PcmAcceptance.QUEUED, playback.submit(pcmFrame(i), 1_000_000L + i))
                assertTrue("queue grew past capacity", playback.pendingPackets <= 4)
            }

            val stats = playback.snapshot()
            assertEquals(101L, stats.accepted)
            assertEquals(96L, stats.droppedOverflow) // 101 submitted - 1 in flight - 4 queued
            assertEquals(4, stats.queuedPackets)
            assertEquals(4 * PcmDownlinkFormat.PACKET_MS, stats.queuedMillis)
            assertEquals(PcmPlayback.DEFAULT_CAPACITY_PACKETS, 6)

            sink.releaseFirstWrite()
            awaitUntil("newest four frames drain") { playback.pendingPackets == 0 }
            awaitUntil("all writes settle") { sink.payloads.size == 5 }
            assertEquals(listOf(0, 97, 98, 99, 100), sink.payloads.map { indexOf(it) })
        } finally {
            playback.stop()
        }
    }

    // ---- mute --------------------------------------------------------------

    @Test
    fun muteDiscardsQueuedAudioAndSuppressesWrites() {
        val sink = RecordingSink(blockFirstWrite = true)
        val playback = PcmPlayback(sink, capacityPackets = 8)
        try {
            assertEquals(PcmAcceptance.QUEUED, playback.submit(pcmFrame(0), 1_000_000))
            assertTrue(sink.awaitFirstWrite())
            assertEquals(PcmAcceptance.QUEUED, playback.submit(pcmFrame(1), 1_000_001))
            assertEquals(PcmAcceptance.QUEUED, playback.submit(pcmFrame(2), 1_000_002))

            playback.mute()

            assertTrue(playback.isMuted)
            assertEquals(0, playback.pendingPackets)
            assertEquals(1, sink.discards.get()) // buffered audio flushed so mute is audible now
            assertEquals(2L, playback.snapshot().droppedOnMute)

            assertEquals(PcmAcceptance.REJECTED_MUTED, playback.submit(pcmFrame(3), 1_000_003))
            assertEquals(1L, playback.snapshot().rejectedMuted)

            sink.releaseFirstWrite()
            awaitUntil("in-flight frame finishes") { sink.payloads.size == 1 }
            Thread.sleep(30) // give a stray write the chance to show up
            assertEquals(listOf(0), sink.payloads.map { indexOf(it) })
        } finally {
            playback.stop()
        }
    }

    @Test
    fun unmuteResumesPlaybackWithoutReplayingOldAudio() {
        val sink = RecordingSink()
        val playback = PcmPlayback(sink)
        try {
            playback.mute()
            assertEquals(PcmAcceptance.REJECTED_MUTED, playback.submit(pcmFrame(1), 1_000_000))
            playback.unmute()
            assertFalse(playback.isMuted)
            assertEquals(PcmAcceptance.QUEUED, playback.submit(pcmFrame(2), 1_000_100))

            awaitUntil("post-unmute frame plays") { sink.payloads.size == 1 }
            assertEquals(2, indexOf(sink.payloads[0]))

            // Repeated mute state changes are idempotent and do not throw.
            playback.mute()
            playback.mute()
            playback.unmute()
            playback.unmute()
        } finally {
            playback.stop()
        }
    }

    // ---- stop --------------------------------------------------------------

    @Test
    fun stopIsIdempotentClosesSinkOnceAndRejectsLateFrames() {
        val sink = RecordingSink()
        val playback = PcmPlayback(sink)
        assertEquals(PcmAcceptance.QUEUED, playback.submit(pcmFrame(1), 1_000_000))
        awaitUntil("frame played before stop") { sink.payloads.size == 1 }

        playback.stop()
        playback.stop()
        playback.close()

        assertTrue(playback.isStopped)
        assertEquals(1, sink.closes.get())
        assertEquals(PcmAcceptance.REJECTED_STOPPED, playback.submit(pcmFrame(2), 1_000_100))
        assertEquals(1L, playback.snapshot().rejectedStopped)
        assertEquals(0, playback.pendingPackets)
        Thread.sleep(20)
        assertEquals(1, sink.payloads.size)
    }

    @Test
    fun stopWithoutAnyFrameReleasesTheSink() {
        val sink = RecordingSink()
        val playback = PcmPlayback(sink)
        playback.stop()
        assertEquals(1, sink.closes.get())
        assertEquals(0L, playback.snapshot().accepted)
    }

    @Test
    fun stopWhileWriterIsBlockedReleasesTheSink() {
        val sink = RecordingSink(blockFirstWrite = true)
        val playback = PcmPlayback(sink)
        playback.submit(pcmFrame(1), 1_000_000)
        assertTrue(sink.awaitFirstWrite())

        val stopper = thread { playback.stop() }
        stopper.join(4_000)
        sink.releaseFirstWrite()
        stopper.join(4_000)

        assertFalse("stop() never finished", stopper.isAlive)
        assertTrue(playback.isStopped)
        assertEquals(1, sink.closes.get())
        assertEquals(PcmAcceptance.REJECTED_STOPPED, playback.submit(pcmFrame(2), 1_000_100))
    }

    // ---- writer resilience -------------------------------------------------

    @Test
    fun transientWriteFailuresDoNotKillTheWriter() {
        val sink = RecordingSink(failuresBeforeSuccess = 1)
        val playback = PcmPlayback(sink)
        try {
            assertEquals(PcmAcceptance.QUEUED, playback.submit(pcmFrame(1), 1_000_000))
            awaitUntil("first write attempt fails") { playback.snapshot().writeFailures >= 1 }
            assertEquals(PcmAcceptance.QUEUED, playback.submit(pcmFrame(2), 1_000_100))

            awaitUntil("writer recovered and played later frames") {
                sink.payloads.isNotEmpty() && playback.pendingPackets == 0
            }
            assertEquals(1L, playback.snapshot().writeFailures)
            assertEquals(1L, playback.snapshot().writtenPackets)
            assertEquals(2, indexOf(sink.payloads[0]))
        } finally {
            playback.stop()
        }
    }

    // ---- concurrency -------------------------------------------------------

    @Test
    fun concurrentSubmitMuteAndStopStayConsistent() {
        val sink = RecordingSink()
        val playback = PcmPlayback(sink, capacityPackets = 8)
        val outcomes = Array(PcmAcceptance.entries.size) { AtomicInteger() }
        val errors = CopyOnWriteArrayList<Throwable>()
        val clock = AtomicLong(0)
        val submitted = AtomicInteger()
        val workers = 4
        val perWorker = 300

        val writers = (1..workers).map {
            thread {
                try {
                    repeat(perWorker) {
                        val stamp = clock.incrementAndGet()
                        val result = playback.submit(pcmFrameWithTimestamp(stamp), stamp)
                        outcomes[result.ordinal].incrementAndGet()
                        submitted.incrementAndGet()
                    }
                } catch (e: Throwable) {
                    errors.add(e)
                }
            }
        }
        val muter = thread {
            try {
                repeat(200) {
                    playback.setMuted(it % 2 == 0)
                    Thread.yield()
                }
                playback.setMuted(false)
            } catch (e: Throwable) {
                errors.add(e)
            }
        }

        writers.forEach { it.join(20_000) }
        muter.join(20_000)
        assertTrue("submit/mute threw: $errors", errors.isEmpty())
        assertFalse("writers stalled", writers.any { it.isAlive })

        val stats = playback.snapshot()
        assertEquals(submitted.get(), outcomes.sumOf { it.get() })
        assertEquals(outcomes[PcmAcceptance.QUEUED.ordinal].get().toLong(), stats.accepted)
        assertEquals(outcomes[PcmAcceptance.REJECTED_STALE.ordinal].get().toLong(), stats.rejectedStale)
        assertEquals(outcomes[PcmAcceptance.REJECTED_MUTED.ordinal].get().toLong(), stats.rejectedMuted)
        // Every accepted frame is written, overflow-dropped, mute-dropped, still queued, or the one
        // frame the writer currently holds — never unaccounted for.
        val inFlight = stats.accepted -
            (stats.writtenPackets + stats.droppedOverflow + stats.droppedOnMute + stats.queuedPackets)
        assertTrue("frame accounting leaked: $inFlight", inFlight in 0L..1L)
        assertEquals(0L, stats.rejectedInvalid)
        assertEquals(0L, stats.rejectedStopped)

        // Whatever survived is still ordered and never duplicated on the speaker.
        var previous = Long.MIN_VALUE
        for (payload in sink.payloads) {
            val stamp = timestampOf(payload)
            assertTrue("played audio went backwards: $stamp after $previous", stamp > previous)
            previous = stamp
        }

        playback.stop()
        assertTrue(playback.isStopped)
        assertEquals(1, sink.closes.get())
    }

    // ---- helpers -----------------------------------------------------------

    private class RecordingSink(
        blockFirstWrite: Boolean = false,
        private val failuresBeforeSuccess: Int = 0
    ) : PcmSink {
        private val gate = CountDownLatch(if (blockFirstWrite) 1 else 0)
        private val entered = CountDownLatch(1)

        val payloads = CopyOnWriteArrayList<ByteArray>()
        val discards = AtomicInteger()
        val closes = AtomicInteger()
        private val attempts = AtomicInteger()

        fun awaitFirstWrite(): Boolean = entered.await(4, TimeUnit.SECONDS)

        fun releaseFirstWrite() = gate.countDown()

        override fun write(bytes: ByteArray, offset: Int, count: Int): Int {
            entered.countDown()
            gate.await(4, TimeUnit.SECONDS)
            if (attempts.incrementAndGet() <= failuresBeforeSuccess) return -1
            payloads.add(bytes.copyOfRange(offset, offset + count))
            return count
        }

        override fun discardBuffered() {
            discards.incrementAndGet()
        }

        override fun close() {
            closes.incrementAndGet()
        }
    }

    private fun assertArrayEquals2(expected: ByteArray, actual: ByteArray) {
        assertEquals("payload length", expected.size, actual.size)
        assertTrue("payload bytes differ", expected.contentEquals(actual))
    }

    private fun awaitUntil(message: String, timeoutMs: Long = 4_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(2)
        }
        assertTrue(message, condition())
    }

    /** 960 B PCM frame whose first four bytes carry [index] big-endian, so order is verifiable. */
    private fun pcmFrame(index: Int, size: Int = PcmDownlinkFormat.MAX_PACKET_BYTES): ByteArray {
        require(size >= 4)
        val bytes = ByteArray(size) { ((index * 31 + it) and 0xFF).toByte() }
        bytes[0] = (index ushr 24).toByte()
        bytes[1] = (index ushr 16).toByte()
        bytes[2] = (index ushr 8).toByte()
        bytes[3] = index.toByte()
        return bytes
    }

    private fun pcmFrameWithTimestamp(timestampUs: Long): ByteArray {
        val bytes = ByteArray(PcmDownlinkFormat.MAX_PACKET_BYTES) { (it and 0xFF).toByte() }
        for (i in 0 until 8) {
            bytes[i] = (timestampUs ushr (8 * (7 - i))).toByte()
        }
        return bytes
    }

    private fun indexOf(payload: ByteArray): Int =
        ((payload[0].toInt() and 0xFF) shl 24) or
            ((payload[1].toInt() and 0xFF) shl 16) or
            ((payload[2].toInt() and 0xFF) shl 8) or
            (payload[3].toInt() and 0xFF)

    private fun timestampOf(payload: ByteArray): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or (payload[i].toLong() and 0xFF)
        }
        return value
    }
}