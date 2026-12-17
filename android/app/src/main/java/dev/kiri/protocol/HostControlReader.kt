package dev.kiri.protocol

import java.nio.ByteBuffer

/** Swift may prefix replies with unframed TCP video until it sees the UDP prime.
 * Skip media (types 1/2, also reserved for an unused handshake) and resync on KIRI. */
internal class HostControlReader {
    private var pending = ByteArray(0)

    fun read(chunk: ByteArray, length: Int = chunk.size): List<ControlFrame> {
        val bytes = if (pending.isEmpty()) chunk.copyOf(length) else pending + chunk.copyOf(length)
        val buffer = ByteBuffer.wrap(bytes)
        var offset = 0
        val frames = mutableListOf<ControlFrame>()
        while (bytes.size - offset >= KiriWire.CONTROL_HEADER_SIZE) {
            val type = ControlType.from(bytes[offset + 4])
            if (buffer.getInt(offset) != KiriWire.MAGIC || type == null ||
                type == ControlType.HELLO || type == ControlType.PAIR_ACK) {
                offset++
                continue
            }
            val size = buffer.getInt(offset + 14)
            if (size !in 0..256 * 1024) {
                offset++
                continue
            }
            val (frame, consumed) = ControlFrame.decode(bytes, offset) ?: break
            frames.add(frame)
            offset += consumed
        }
        pending = bytes.copyOfRange(offset, bytes.size)
        return frames
    }
}