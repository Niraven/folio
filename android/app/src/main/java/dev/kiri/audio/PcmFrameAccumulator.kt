package dev.kiri.audio

import dev.kiri.session.KiriAudio

/** Accumulates partial AudioRecord reads without emitting short wire frames. */
internal class PcmFrameAccumulator(frameSamples: Int) {
    val samples = ShortArray(frameSamples)
    private val payload = ByteArray(frameSamples * KiriAudio.BYTES_PER_SAMPLE)
    var filled = 0
        private set
    val remaining: Int get() = samples.size - filled
    private var startedAtNs: Long? = null
    private var zeroFrames = 0

    fun advance(count: Int, nowNs: Long = System.nanoTime()): Boolean {
        require(count in 1..remaining)
        if (filled == 0) startedAtNs = nowNs
        filled += count
        return filled == samples.size
    }

    /** Encode one full frame. Sustained digital zeros indicate unusable capture, not quiet speech. */
    fun encode(): ByteArray? {
        check(remaining == 0)
        var nonzero = false
        for (i in samples.indices) {
            val sample = samples[i].toInt()
            nonzero = nonzero || sample != 0
            payload[2 * i] = sample.toByte()
            payload[2 * i + 1] = (sample shr 8).toByte()
        }
        zeroFrames = if (nonzero) 0 else zeroFrames + 1
        return payload.takeIf { zeroFrames < 2_000 / KiriAudio.FRAME_MS }
    }
    fun isStale(nowNs: Long, maxAgeNs: Long): Boolean {
        require(maxAgeNs > 0)
        val started = startedAtNs ?: return false
        return nowNs - started >= maxAgeNs
    }
    fun reset() { filled = 0; startedAtNs = null }
}