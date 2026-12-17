package dev.kiri.audio

/** Accumulates partial AudioRecord reads without emitting short wire frames. */
internal class PcmFrameAccumulator(frameBytes: Int) {
    val buffer = ByteArray(frameBytes)
    var filled = 0
        private set
    val remaining: Int get() = buffer.size - filled
    private var startedAtNs: Long? = null
    fun advance(bytes: Int, nowNs: Long = System.nanoTime()): Boolean {
        require(bytes in 1..remaining)
        if (filled == 0) startedAtNs = nowNs
        filled += bytes
        return filled == buffer.size
    }
    fun isStale(nowNs: Long, maxAgeNs: Long): Boolean {
        require(maxAgeNs > 0)
        val started = startedAtNs ?: return false
        return nowNs - started >= maxAgeNs
    }
    fun reset() { filled = 0; startedAtNs = null }
}