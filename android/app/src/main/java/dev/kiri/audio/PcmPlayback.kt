package dev.kiri.audio

import dev.kiri.protocol.MediaKind
import dev.kiri.protocol.MediaPacket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/**
 * Downstream wire format for host audio carried in `MediaKind.AUDIO_DOWN` media packets.
 *
 * Raw little-endian PCM16, mono, 48 kHz, at most 480 samples (960 B) per packet, so one frame
 * fits a single MTU-safe datagram next to the 24-byte media header. Packet timestamps are
 * host-monotonic microseconds and must strictly increase on the wire.
 */
object PcmDownlinkFormat {
    const val SAMPLE_RATE: Int = 48_000
    const val CHANNEL_COUNT: Int = 1
    const val BYTES_PER_SAMPLE: Int = 2
    const val SAMPLES_PER_PACKET: Int = 480
    const val MAX_PACKET_BYTES: Int = SAMPLES_PER_PACKET * CHANNEL_COUNT * BYTES_PER_SAMPLE

    /** Playback duration of one wire packet (10 ms at 48 kHz mono). */
    const val PACKET_MS: Int = SAMPLES_PER_PACKET * 1_000 / SAMPLE_RATE
}

/** Outcome of one [PcmPlayback.submit] call. Exactly one is returned per submitted frame. */
enum class PcmAcceptance {
    /** Frame is queued for the speaker. */
    QUEUED,

    /** Payload is empty, odd-length, or larger than [PcmDownlinkFormat.MAX_PACKET_BYTES]. */
    REJECTED_INVALID,

    /** Timestamp is not strictly newer than the last queued frame (duplicate or reordered). */
    REJECTED_STALE,

    /** Output is muted, so the frame is intentionally discarded. */
    REJECTED_MUTED,

    /** [PcmPlayback.stop] already ran; the player owns no output any more. */
    REJECTED_STOPPED
}

/**
 * Audio output device behind [PcmPlayback].
 *
 * [write] and [close] arrive on the playback writer thread only. [discardBuffered] may be called
 * from a control thread at any time (mute), so implementations must tolerate it racing a blocking
 * [write] — `AudioTrack` does.
 */
interface PcmSink : AutoCloseable {
    /**
     * Blocking write of `count` bytes from `bytes[offset]`.
     * Returns the number of bytes accepted, or a value <= 0 when the sink refused the buffer.
     */
    fun write(bytes: ByteArray, offset: Int, count: Int): Int

    /** Throw away audio the sink already accepted so it never reaches the speaker. */
    fun discardBuffered()

    override fun close()
}

/**
 * Bounded, low-latency PCM16 playback queue for `AUDIO_DOWN` frames.
 *
 * Threading contract:
 * - [submit] is safe from any thread (the session's UDP receive loop calls it).
 * - [setMuted], [resetTimeline], [stop] and [snapshot] are safe from any other thread.
 * - One writer thread drains the queue into [sink]; it is created on the first accepted frame and
 *   never allocates per frame (payloads are copied into pre-allocated ring slots).
 *
 * Latency contract: the ring holds at most [capacityPackets] frames (`10 ms` each by default at
 * 48 kHz) so end-to-end delay stays bounded. When it overflows the **oldest** frame is dropped,
 * because stale audio is worse than a gap for a remote desktop.
 *
 * Mute and stop are idempotent and safe to race with [submit]: after [stop] returns no thread
 * writes to the sink again and the sink is closed exactly once.
 */
class PcmPlayback(
    private val sink: PcmSink,
    val capacityPackets: Int = DEFAULT_CAPACITY_PACKETS,
    private val threadName: String = "kiri-audio-down",
    /** Runs on the writer thread before the first write, e.g. to raise its OS priority. */
    private val onWriterThreadStart: (() -> Unit)? = null
) : AutoCloseable {

    init {
        require(capacityPackets >= 1) { "capacityPackets must be >= 1, was $capacityPackets" }
    }

    private val lock = ReentrantLock()
    private val work = lock.newCondition()

    // Ring of pre-allocated payload slots; guard with [lock].
    private val slots = Array(capacityPackets) { ByteArray(PcmDownlinkFormat.MAX_PACKET_BYTES) }
    private val slotSizes = IntArray(capacityPackets)
    private var head = 0
    private var count = 0
    private var lastQueuedTimestampUs = Long.MIN_VALUE

    private var writer: Thread? = null
    private var muted = false
    private var stopped = false

    private var acceptedCount = 0L
    private var writtenPackets = 0L
    private var writtenBytes = 0L
    private var droppedOverflowCount = 0L
    private var droppedMutedCount = 0L
    private var invalidCount = 0L
    private var staleCount = 0L
    private var mutedRejects = 0L
    private var stoppedRejects = 0L
    private var writeFailures = 0L

    private val sinkClosed = AtomicBoolean(false)

    /** Frames currently waiting in the ring, excluding the one the writer may be playing. */
    val pendingPackets: Int
        get() = lock.withLockValue { count }

    val isMuted: Boolean
        get() = lock.withLockValue { muted }

    val isStopped: Boolean
        get() = lock.withLockValue { stopped }

    /** Immutable counter snapshot for telemetry; never blocks playback. */
    fun snapshot(): Stats = lock.withLockValue {
        Stats(
            accepted = acceptedCount,
            writtenPackets = writtenPackets,
            writtenBytes = writtenBytes,
            droppedOverflow = droppedOverflowCount,
            droppedOnMute = droppedMutedCount,
            rejectedInvalid = invalidCount,
            rejectedStale = staleCount,
            rejectedMuted = mutedRejects,
            rejectedStopped = stoppedRejects,
            writeFailures = writeFailures,
            queuedPackets = count,
            capacityPackets = capacityPackets,
            muted = muted,
            stopped = stopped
        )
    }

    /**
     * Queue one `AUDIO_DOWN` payload. [timestampUs] is the host-monotonic capture stamp in µs and
     * must be strictly greater than the last queued frame's stamp.
     */
    fun submit(payload: ByteArray, timestampUs: Long): PcmAcceptance = lock.withLockValue {
        if (stopped) {
            stoppedRejects++
            return@withLockValue PcmAcceptance.REJECTED_STOPPED
        }
        val size = payload.size
        if (size == 0 || size > PcmDownlinkFormat.MAX_PACKET_BYTES ||
            size % PcmDownlinkFormat.BYTES_PER_SAMPLE != 0
        ) {
            invalidCount++
            return@withLockValue PcmAcceptance.REJECTED_INVALID
        }
        if (timestampUs <= lastQueuedTimestampUs) {
            staleCount++
            return@withLockValue PcmAcceptance.REJECTED_STALE
        }
        lastQueuedTimestampUs = timestampUs
        if (muted) {
            mutedRejects++
            return@withLockValue PcmAcceptance.REJECTED_MUTED
        }
        if (count == capacityPackets) {
            head = (head + 1) % capacityPackets
            count--
            droppedOverflowCount++
        }
        val tail = (head + count) % capacityPackets
        System.arraycopy(payload, 0, slots[tail], 0, size)
        slotSizes[tail] = size
        count++
        acceptedCount++
        startWriter()
        work.signal()
        PcmAcceptance.QUEUED
    }

    /** Queue a decoded media packet, rejecting any non-`AUDIO_DOWN` kind. */
    fun submit(packet: MediaPacket): PcmAcceptance =
        if (packet.kind == MediaKind.AUDIO_DOWN) submit(packet.payload, packet.timestampUs)
        else lock.withLockValue {
            if (stopped) {
                stoppedRejects++
                PcmAcceptance.REJECTED_STOPPED
            } else {
                invalidCount++
                PcmAcceptance.REJECTED_INVALID
            }
        }

    /**
     * Mute or unmute the output. Muting drops every queued frame and flushes what the sink already
     * buffered, so unmuting never replays stale audio.
     */
    fun setMuted(muted: Boolean) {
        lock.lock()
        try {
            if (this.muted == muted) return
            this.muted = muted
            if (muted) {
                droppedMutedCount += count
                count = 0
            }
        } finally {
            lock.unlock()
        }
        if (muted) {
            try {
                sink.discardBuffered()
            } catch (_: Exception) {
                // A dead sink must not break mute from the UI thread.
            }
        }
    }

    fun mute() = setMuted(true)

    fun unmute() = setMuted(false)

    /** Accept a host clock that restarted (new session) after a drop, without dropping the queue. */
    fun resetTimeline() {
        lock.lock()
        try {
            lastQueuedTimestampUs = Long.MIN_VALUE
        } finally {
            lock.unlock()
        }
    }

    /**
     * Stop playback, release the writer thread, and close the sink exactly once. Idempotent; safe
     * to call from any thread, including while [submit] is running.
     */
    fun stop() {
        val worker: Thread?
        lock.lock()
        try {
            if (stopped) return
            stopped = true
            count = 0
            worker = writer
            writer = null
            work.signalAll()
        } finally {
            lock.unlock()
        }
        runCatching { sink.discardBuffered() }
        if (worker != null && worker !== Thread.currentThread()) {
            try {
                worker.join(STOP_JOIN_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        // Releasing the sink is what unblocks a write that outlived the join timeout.
        if (sinkClosed.compareAndSet(false, true)) {
            try {
                sink.close()
            } catch (_: Exception) {
                // Shutdown must not throw.
            }
        }
    }

    override fun close() = stop()

    /** Must be called with [lock] held. */
    private fun startWriter() {
        if (writer != null || stopped) return
        val thread = Thread({ writerLoop() }, threadName).apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 2
        }
        writer = thread
        thread.start()
    }

    private fun writerLoop() {
        try {
            onWriterThreadStart?.invoke()
        } catch (_: Throwable) {
            // Priority hint only.
        }
        // Staging copy: the ring slot is recycled by submitters while the sink blocks.
        val staging = ByteArray(PcmDownlinkFormat.MAX_PACKET_BYTES)
        while (true) {
            var size = 0
            lock.lock()
            try {
                while (count == 0 && !stopped) {
                    work.await()
                }
                if (stopped) return
                if (muted) {
                    count = 0
                    continue
                }
                size = slotSizes[head]
                System.arraycopy(slots[head], 0, staging, 0, size)
                head = (head + 1) % capacityPackets
                count--
            } catch (_: InterruptedException) {
                return
            } finally {
                lock.unlock()
            }

            val written = try {
                sink.write(staging, 0, size)
            } catch (_: Exception) {
                -1
            }

            lock.lock()
            try {
                if (written > 0) {
                    writtenPackets++
                    writtenBytes += written
                } else {
                    writeFailures++
                }
            } finally {
                lock.unlock()
            }
        }
    }

    /** Counters reported by [snapshot]. */
    data class Stats(
        val accepted: Long,
        val writtenPackets: Long,
        val writtenBytes: Long,
        val droppedOverflow: Long,
        val droppedOnMute: Long,
        val rejectedInvalid: Long,
        val rejectedStale: Long,
        val rejectedMuted: Long,
        val rejectedStopped: Long,
        val writeFailures: Long,
        val queuedPackets: Int,
        val capacityPackets: Int,
        val muted: Boolean,
        val stopped: Boolean
    ) {
        /** Worst-case queued audio still ahead of the speaker. */
        val queuedMillis: Int get() = queuedPackets * PcmDownlinkFormat.PACKET_MS
    }

    companion object {
        /** ~60 ms of jitter buffer, in 10 ms frames. */
        const val DEFAULT_CAPACITY_PACKETS: Int = 6

        /** Bound on waiting for the writer thread to leave a blocking write. */
        const val STOP_JOIN_MS: Long = 750L
    }
}

private inline fun <T> ReentrantLock.withLockValue(block: () -> T): T {
    lock()
    try {
        return block()
    } finally {
        unlock()
    }
}