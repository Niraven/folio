package dev.kiri.audio

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure JVM-testable RFC 7845 Opus Codec-Specific Data (CSD) builder and PCM16 chunk slicer
 * used by [OpusAudioDecoder].
 */
object OpusCsd {
    const val SAMPLE_RATE: Int = 48_000
    const val CHANNEL_COUNT: Int = 1
    const val PRE_SKIP_SAMPLES: Int = 312
    const val PRE_SKIP_NS: Long = PRE_SKIP_SAMPLES.toLong() * 1_000_000_000L / SAMPLE_RATE.toLong()
    const val SEEK_PREROLL_NS: Long = 80_000_000L
    const val OPUS_HEAD_SIZE: Int = 19

    private val MAGIC = byteArrayOf(
        'O'.code.toByte(), 'p'.code.toByte(), 'u'.code.toByte(), 's'.code.toByte(),
        'H'.code.toByte(), 'e'.code.toByte(), 'a'.code.toByte(), 'd'.code.toByte()
    )

    /**
     * Builds the 19-byte RFC 7845 Section 5.1 `OpusHead` identification header:
     * - bytes 0..7:  `"OpusHead"`
     * - byte  8:     version = 1
     * - byte  9:     output channel count (1)
     * - bytes 10..11: pre-skip (uint16 LE, default 312)
     * - bytes 12..15: input sample rate (uint32 LE, default 48000)
     * - bytes 16..17: output gain (int16 LE, default 0)
     * - byte  18:    channel mapping family (0)
     */
    fun buildOpusHead(
        sampleRate: Int = SAMPLE_RATE,
        channels: Int = CHANNEL_COUNT,
        preSkip: Int = PRE_SKIP_SAMPLES,
        outputGain: Int = 0,
        channelMappingFamily: Int = 0
    ): ByteArray {
        val buf = ByteBuffer.allocate(OPUS_HEAD_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(MAGIC)
        buf.put(1.toByte())
        buf.put(channels.toByte())
        buf.putShort(preSkip.toShort())
        buf.putInt(sampleRate)
        buf.putShort(outputGain.toShort())
        buf.put(channelMappingFamily.toByte())
        return buf.array()
    }

    /** Returns a ready-to-read [ByteBuffer] containing the 19-byte `OpusHead` CSD (`csd-0`). */
    fun buildOpusHeadBuffer(
        sampleRate: Int = SAMPLE_RATE,
        channels: Int = CHANNEL_COUNT,
        preSkip: Int = PRE_SKIP_SAMPLES,
        outputGain: Int = 0,
        channelMappingFamily: Int = 0
    ): ByteBuffer = ByteBuffer.wrap(
        buildOpusHead(sampleRate, channels, preSkip, outputGain, channelMappingFamily)
    )

    /** Returns an 8-byte little-endian [ByteBuffer] for `csd-1` (codec delay / pre-skip in ns). */
    fun buildPreSkipNsBuffer(preSkipNs: Long = PRE_SKIP_NS): ByteBuffer =
        buildLeLongBuffer(preSkipNs)

    /** Returns an 8-byte little-endian [ByteBuffer] for `csd-2` (seek pre-roll in ns, 80 ms). */
    fun buildSeekPrerollNsBuffer(seekPrerollNs: Long = SEEK_PREROLL_NS): ByteBuffer =
        buildLeLongBuffer(seekPrerollNs)

    fun buildLeLongBuffer(value: Long): ByteBuffer =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).apply { flip() }

    /**
     * Slices decoded PCM16 bytes into chunks of at most [maxChunkBytes] (default 960 B = 10 ms at
     * 48 kHz mono) with strictly increasing microsecond timestamps so [PcmPlayback.submit] accepts
     * every chunk. Returns the last emitted timestamp (or [lastTimestampUs] if nothing was emitted).
     */
    fun emitPcmChunks(
        pcm: ByteArray,
        length: Int = pcm.size,
        baseTimestampUs: Long,
        lastTimestampUs: Long,
        sampleRate: Int = PcmDownlinkFormat.SAMPLE_RATE,
        maxChunkBytes: Int = PcmDownlinkFormat.MAX_PACKET_BYTES,
        onPcmChunk: (ByteArray, Long) -> Unit
    ): Long {
        val bytesPerSample = PcmDownlinkFormat.BYTES_PER_SAMPLE
        val alignedChunkMax = (maxChunkBytes / bytesPerSample) * bytesPerSample
        val usableLen = (minOf(length, pcm.size) / bytesPerSample) * bytesPerSample
        if (usableLen <= 0 || alignedChunkMax <= 0) return lastTimestampUs

        var offset = 0
        var prevTs = lastTimestampUs
        while (offset < usableLen) {
            val chunkLen = minOf(alignedChunkMax, usableLen - offset)
            val chunk = pcm.copyOfRange(offset, offset + chunkLen)
            val sampleOffset = (offset / bytesPerSample).toLong()
            val proposedTs = baseTimestampUs + sampleOffset * 1_000_000L / sampleRate.toLong()
            val ts = if (prevTs == Long.MIN_VALUE) proposedTs else maxOf(proposedTs, prevTs + 1L)
            onPcmChunk(chunk, ts)
            prevTs = ts
            offset += chunkLen
        }
        return prevTs
    }
}

/**
 * Decodes incoming 48 kHz mono Opus `AUDIO_DOWN` packets via Android's built-in
 * `MediaCodec` (`audio/opus`) into PCM16 chunks sized for [PcmPlayback].
 *
 * Thread-safe across a dedicated decode executor and asynchronous [close].
 */
class OpusAudioDecoder : AutoCloseable {
    private val lock = Any()
    private var codec: MediaCodec? = null
    private var failed = false
    @Volatile private var closed = false
    private var lastOutputTimestampUs: Long = Long.MIN_VALUE

    fun decode(
        opusPayload: ByteArray,
        timestampUs: Long,
        onPcmChunk: (ByteArray, Long) -> Unit
    ) {
        if (closed || opusPayload.isEmpty()) return
        synchronized(lock) {
            if (closed) return
            val decoder = ensureCodec() ?: return
            try {
                val inputIndex = decoder.dequeueInputBuffer(INPUT_TIMEOUT_US)
                if (inputIndex >= 0) {
                    val inputBuffer = decoder.getInputBuffer(inputIndex)
                    if (inputBuffer != null && inputBuffer.capacity() >= opusPayload.size) {
                        inputBuffer.clear()
                        inputBuffer.put(opusPayload)
                        decoder.queueInputBuffer(inputIndex, 0, opusPayload.size, timestampUs, 0)
                    } else {
                        decoder.queueInputBuffer(inputIndex, 0, 0, timestampUs, 0)
                    }
                }

                val info = MediaCodec.BufferInfo()
                var drainedAny = false
                while (true) {
                    val timeoutUs = if (drainedAny) 0L else FIRST_OUTPUT_TIMEOUT_US
                    val outputIndex = decoder.dequeueOutputBuffer(info, timeoutUs)
                    if (outputIndex >= 0) {
                        try {
                            val outBuf = decoder.getOutputBuffer(outputIndex)
                            if (outBuf != null && info.size > 0) {
                                val pcm = ByteArray(info.size)
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                outBuf.get(pcm)
                                val baseTs = if (info.presentationTimeUs > 0L) info.presentationTimeUs else timestampUs
                                lastOutputTimestampUs = OpusCsd.emitPcmChunks(
                                    pcm = pcm,
                                    length = info.size,
                                    baseTimestampUs = baseTs,
                                    lastTimestampUs = lastOutputTimestampUs,
                                    onPcmChunk = onPcmChunk
                                )
                            }
                        } finally {
                            decoder.releaseOutputBuffer(outputIndex, false)
                        }
                        drainedAny = true
                    } else if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        continue
                    } else {
                        break
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Opus decode failed; resetting decoder", t)
                resetLocked()
            }
        }
    }

    fun reset() {
        synchronized(lock) {
            resetLocked()
        }
    }

    override fun close() {
        closed = true
        synchronized(lock) {
            resetLocked()
        }
    }

    private fun resetLocked() {
        val current = codec
        codec = null
        failed = false
        lastOutputTimestampUs = Long.MIN_VALUE
        if (current != null) {
            runCatching { current.stop() }
            runCatching { current.release() }
        }
    }

    private fun ensureCodec(): MediaCodec? {
        if (closed || failed) return null
        codec?.let { return it }
        var created: MediaCodec? = null
        return try {
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_OPUS,
                OpusCsd.SAMPLE_RATE,
                OpusCsd.CHANNEL_COUNT
            )
            format.setByteBuffer("csd-0", OpusCsd.buildOpusHeadBuffer())
            format.setByteBuffer("csd-1", OpusCsd.buildPreSkipNsBuffer())
            format.setByteBuffer("csd-2", OpusCsd.buildSeekPrerollNsBuffer())

            created = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            created.configure(format, null, null, 0)
            created.start()
            codec = created
            created
        } catch (t: Throwable) {
            Log.w(TAG, "Could not initialize Android Opus MediaCodec decoder", t)
            runCatching { created?.release() }
            failed = true
            null
        }
    }

    private companion object {
        const val TAG = "FolioOpusDecoder"
        const val INPUT_TIMEOUT_US = 5_000L
        const val FIRST_OUTPUT_TIMEOUT_US = 2_000L
    }
}
