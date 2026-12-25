package dev.kiri.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Bit-exact Kotlin mirror of Swift KiriWire v1.
 * Supports zero-copy Big-Endian control framing, revision-locked foldable geometry,
 * MTU-safe UDP video slicing, and single-packet-loss XOR Forward Error Correction.
 */
object KiriWire {
    const val MAGIC: Int = 0x4B495249 // "KIRI"
    const val CONTROL_PORT: Int = 7710
    const val MEDIA_PORT: Int = 7713
    const val AUDIO_UP_PORT: Int = 7714
    const val BONJOUR_TYPE: String = "_kiri._tcp."
    const val MAX_UDP_SLICE_PAYLOAD: Int = 1360
    const val CONTROL_HEADER_SIZE: Int = 18
    const val MEDIA_HEADER_SIZE: Int = 24
}

enum class ControlType(val code: Byte) {
    HELLO(0x01),
    PAIR_ACK(0x02),
    RESIZE_DISPLAY(0x10),
    INPUT_POINTER(0x11),
    INPUT_KEY(0x12),
    RELEASE_ALL_INPUT(0x13),
    WINDOW_LIST_REQ(0x20),
    WINDOW_LIST_RESP(0x21),
    BRING_WINDOW(0x22),
    HEARTBEAT_PING(0x30),
    HEARTBEAT_PONG(0x31),
    REQUEST_IDR(0x32),
    AGENT_STATE(0x40),
    AGENT_PAUSE(0x41),
    AGENT_STOP(0x42),
    AGENT_STOP_ACK(0x43),
    CLIPBOARD_SYNC(0x50),
    STREAM_FEEDBACK(0x51),
    SYSTEM_AUDIO_ENABLE(0x70);

    companion object {
        fun from(b: Byte): ControlType? = when (b.toInt()) {
            0x01 -> HELLO
            0x02 -> PAIR_ACK
            0x10 -> RESIZE_DISPLAY
            0x11 -> INPUT_POINTER
            0x12 -> INPUT_KEY
            0x13 -> RELEASE_ALL_INPUT
            0x20 -> WINDOW_LIST_REQ
            0x21 -> WINDOW_LIST_RESP
            0x22 -> BRING_WINDOW
            0x30 -> HEARTBEAT_PING
            0x31 -> HEARTBEAT_PONG
            0x32 -> REQUEST_IDR
            0x40 -> AGENT_STATE
            0x41 -> AGENT_PAUSE
            0x42 -> AGENT_STOP
            0x43 -> AGENT_STOP_ACK
            0x50 -> CLIPBOARD_SYNC
            0x51 -> STREAM_FEEDBACK
            0x70 -> SYSTEM_AUDIO_ENABLE
            else -> null
        }
    }
}

enum class MediaKind(val code: Byte) {
    VIDEO_SLICE(0x01),
    VIDEO_FEC_PARITY(0x02),
    AUDIO_DOWN(0x03),
    AUDIO_UP(0x04);

    companion object {
        fun from(b: Byte): MediaKind? = when (b.toInt()) {
            0x01 -> VIDEO_SLICE
            0x02 -> VIDEO_FEC_PARITY
            0x03 -> AUDIO_DOWN
            0x04 -> AUDIO_UP
            else -> null
        }
    }
}

object MediaFlags {
    const val HEVC: Int = 1 shl 0
    const val KEYFRAME: Int = 1 shl 1
    const val SETTLED_STILL: Int = 1 shl 2
    const val OPUS: Int = 1 shl 3
}

enum class FoldPosture(val code: Byte) {
    COVER(0),
    UNFOLDED(1),
    FLEX_LAPTOP(2),
    SPLIT_SCREEN(3),
    EXTERNAL_MONITOR(4);

    companion object {
        fun from(b: Byte): FoldPosture? = when (b.toInt()) {
            0 -> COVER
            1 -> UNFOLDED
            2 -> FLEX_LAPTOP
            3 -> SPLIT_SCREEN
            4 -> EXTERNAL_MONITOR
            else -> null
        }
    }
}

enum class PointerKind(val code: Byte) {
    MOVE_ABSOLUTE(0),
    LEFT_DOWN(1),
    LEFT_UP(2),
    RIGHT_DOWN(3),
    RIGHT_UP(4),
    SCROLL(5),
    PINCH(6),
    MOVE_RELATIVE(7);

    companion object {
        fun from(b: Byte): PointerKind? = when (b.toInt()) {
            0 -> MOVE_ABSOLUTE
            1 -> LEFT_DOWN
            2 -> LEFT_UP
            3 -> RIGHT_DOWN
            4 -> RIGHT_UP
            5 -> SCROLL
            6 -> PINCH
            7 -> MOVE_RELATIVE
            else -> null
        }
    }
}

data class ControlFrame(
    val type: ControlType,
    val flags: Byte = 0,
    val layoutRev: Int = 0,
    val seq: Int = 0,
    val payload: ByteArray = ByteArray(0)
) {
    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(KiriWire.CONTROL_HEADER_SIZE + payload.size)
            .order(ByteOrder.BIG_ENDIAN)
        buf.putInt(KiriWire.MAGIC)
        buf.put(type.code)
        buf.put(flags)
        buf.putInt(layoutRev)
        buf.putInt(seq)
        buf.putInt(payload.size)
        buf.put(payload)
        return buf.array()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ControlFrame) return false
        return type == other.type && flags == other.flags && layoutRev == other.layoutRev &&
            seq == other.seq && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var r = type.hashCode()
        r = 31 * r + flags
        r = 31 * r + layoutRev
        r = 31 * r + seq
        r = 31 * r + payload.contentHashCode()
        return r
    }

    companion object {
        fun decode(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Pair<ControlFrame, Int>? {
            if (offset < 0 || length < KiriWire.CONTROL_HEADER_SIZE || offset > bytes.size - length) return null
            if (readIntBE(bytes, offset) != KiriWire.MAGIC) return null
            val type = ControlType.from(bytes[offset + 4]) ?: return null
            val flags = bytes[offset + 5]
            val rev = readIntBE(bytes, offset + 6)
            val seq = readIntBE(bytes, offset + 10)
            val plen = readIntBE(bytes, offset + 14)
            if (plen < 0 || plen > length - KiriWire.CONTROL_HEADER_SIZE) return null
            val payload = ByteArray(plen)
            System.arraycopy(bytes, offset + KiriWire.CONTROL_HEADER_SIZE, payload, 0, plen)
            return ControlFrame(type, flags, rev, seq, payload) to (KiriWire.CONTROL_HEADER_SIZE + plen)
        }
    }
}

data class ResizeRequest(
    val widthPx: Int,
    val heightPx: Int,
    val scaleX100: Int,
    val fps: Int,
    val posture: FoldPosture,
    val mirror: Boolean = false
) {
    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN)
        buf.putShort(widthPx.toShort())
        buf.putShort(heightPx.toShort())
        buf.putShort(scaleX100.toShort())
        buf.put(fps.toByte())
        buf.put(posture.code)
        buf.put(if (mirror) 1.toByte() else 0.toByte())
        return buf.array()
    }
}

data class PointerEvent(
    val kind: PointerKind,
    val xNorm: Float,
    val yNorm: Float,
    val dx: Float = 0f,
    val dy: Float = 0f,
    val modifiers: Int = 0
) {
    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(19).order(ByteOrder.BIG_ENDIAN)
        buf.put(kind.code)
        buf.putFloat(xNorm)
        buf.putFloat(yNorm)
        buf.putFloat(dx)
        buf.putFloat(dy)
        buf.putShort(modifiers.toShort())
        return buf.array()
    }
}

data class StreamFeedback(
    val rttMs: Int,
    val lossPermille: Int,
    val fps: Int,
    val jitterMs: Int,
    val rxKbps: Int
) {
    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
        buf.putShort(rttMs.coerceIn(0, 0xFFFF).toShort())
        buf.putShort(lossPermille.coerceIn(0, 0xFFFF).toShort())
        buf.putShort(fps.coerceIn(0, 0xFFFF).toShort())
        buf.putShort(jitterMs.coerceIn(0, 0xFFFF).toShort())
        buf.putInt(rxKbps.coerceAtLeast(0))
        return buf.array()
    }

    companion object {
        fun decode(payload: ByteArray): StreamFeedback? {
            if (payload.size < 12) return null
            return StreamFeedback(
                rttMs = readUShortBE(payload, 0),
                lossPermille = readUShortBE(payload, 2),
                fps = readUShortBE(payload, 4),
                jitterMs = readUShortBE(payload, 6),
                rxKbps = readIntBE(payload, 8)
            )
        }
    }
}

data class MediaPacket(
    val kind: MediaKind,
    val flags: Int,
    val layoutRev: Int,
    val frameSeq: Int,
    val sliceIdx: Int,
    val sliceCount: Int,
    val timestampUs: Long,
    val payload: ByteArray
) {
    fun encode(): ByteArray {
        val out = ByteArray(KiriWire.MEDIA_HEADER_SIZE + payload.size)
        writeIntBE(out, 0, KiriWire.MAGIC)
        out[4] = kind.code
        out[5] = flags.toByte()
        writeIntBE(out, 6, layoutRev)
        writeIntBE(out, 10, frameSeq)
        out[14] = (sliceIdx ushr 8).toByte()
        out[15] = sliceIdx.toByte()
        out[16] = (sliceCount ushr 8).toByte()
        out[17] = sliceCount.toByte()
        out[18] = (timestampUs ushr 40).toByte()
        out[19] = (timestampUs ushr 32).toByte()
        out[20] = (timestampUs ushr 24).toByte()
        out[21] = (timestampUs ushr 16).toByte()
        out[22] = (timestampUs ushr 8).toByte()
        out[23] = timestampUs.toByte()
        System.arraycopy(payload, 0, out, KiriWire.MEDIA_HEADER_SIZE, payload.size)
        return out
    }

    companion object {
        fun decode(bytes: ByteArray, length: Int = bytes.size): MediaPacket? {
            if (length < KiriWire.MEDIA_HEADER_SIZE || length > bytes.size) return null
            if (readIntBE(bytes, 0) != KiriWire.MAGIC) return null
            val kind = MediaKind.from(bytes[4]) ?: return null
            val flags = bytes[5].toInt() and 0xFF
            val rev = readIntBE(bytes, 6)
            val seq = readIntBE(bytes, 10)
            val idx = readUShortBE(bytes, 14)
            val count = readUShortBE(bytes, 16)
            val ts = readU48BE(bytes, 18)
            val payloadLen = length - KiriWire.MEDIA_HEADER_SIZE
            val payload = ByteArray(payloadLen)
            System.arraycopy(bytes, KiriWire.MEDIA_HEADER_SIZE, payload, 0, payloadLen)
            return MediaPacket(kind, flags, rev, seq, idx, count, ts, payload)
        }
    }
}

/**
 * Single-packet-loss XOR Forward Error Correction slicer & reassembler.
 * Identical wire layout to Swift KiriFec so Mac -> Android recovers any 1 dropped UDP slice in 0ms.
 */
object KiriFec {
    fun validStride(size: Int) = size == 1152 || size == KiriWire.MAX_UDP_SLICE_PAYLOAD
    // Bound each access unit to ~5 MiB even if the wire count is corrupt.
    const val MAX_SLICES = 4096

    fun sliceFrame(
        frameData: ByteArray,
        flags: Int,
        layoutRev: Int,
        frameSeq: Int,
        timestampUs: Long,
        includeParity: Boolean
    ): List<MediaPacket> {
        val mtu = KiriWire.MAX_UDP_SLICE_PAYLOAD
        val total = maxOf(1, (frameData.size + mtu - 1) / mtu)
        val useStriped = includeParity && total > 12
        val emitLegacyParity = includeParity && total in 2..12
        val stripeCountEstimate = if (useStriped) (total + 7) / 8 else 0
        val out = ArrayList<MediaPacket>(total + (if (emitLegacyParity) 1 else 0) + stripeCountEstimate)
        val parityBuf = if (emitLegacyParity) ByteArray(4 + minOf(mtu, frameData.size)) else null
        if (parityBuf != null) writeIntBE(parityBuf, 0, frameData.size)

        for (i in 0 until total) {
            val start = i * mtu
            val end = minOf(start + mtu, frameData.size)
            val chunk = frameData.copyOfRange(start, end)
            if (parityBuf != null) {
                xorInto(parityBuf, 4, chunk, chunk.size)
            }
            out.add(MediaPacket(MediaKind.VIDEO_SLICE, flags, layoutRev, frameSeq, i, total, timestampUs, chunk))
        }

        if (parityBuf != null) {
            out.add(MediaPacket(MediaKind.VIDEO_FEC_PARITY, flags, layoutRev, frameSeq, total, total, timestampUs, parityBuf))
        } else if (useStriped) {
            val stripeSize = 8
            var groupStart = 0
            var g = 0
            while (groupStart < total) {
                val remaining = total - groupStart
                val groupCount = if (remaining == stripeSize + 1) remaining else minOf(stripeSize, remaining)
                val stripeBuf = ByteArray(8 + mtu)
                writeIntBE(stripeBuf, 0, frameData.size)
                writeUShortBE(stripeBuf, 4, groupStart)
                writeUShortBE(stripeBuf, 6, groupCount)
                for (i in groupStart until groupStart + groupCount) {
                    val chunk = out[i].payload
                    xorInto(stripeBuf, 8, chunk, chunk.size)
                }
                out.add(
                    MediaPacket(
                        MediaKind.VIDEO_FEC_PARITY,
                        flags,
                        layoutRev,
                        frameSeq,
                        total + 1 + g,
                        total,
                        timestampUs,
                        stripeBuf
                    )
                )
                groupStart += groupCount
                g++
            }
        }
        return out
    }

    fun reassemble(slices: Map<Int, ByteArray>, parity: ByteArray?, sliceCount: Int): ByteArray? {
        if (sliceCount !in 1..MAX_SLICES) return null
        if (slices.size == sliceCount) {
            var totalLen = 0
            for (i in 0 until sliceCount) totalLen += slices[i]?.size ?: return null
            val out = ByteArray(totalLen)
            var pos = 0
            for (i in 0 until sliceCount) {
                val s = slices[i] ?: return null
                System.arraycopy(s, 0, out, pos, s.size)
                pos += s.size
            }
            return out
        }
        if (sliceCount < 2 || slices.size != sliceCount - 1 || parity == null || parity.size < 4) return null
        val origLen = readIntBE(parity, 0)
        val mtu = parity.size - 4
        if (!validStride(mtu)) return null
        val tailLong = origLen.toLong() - (sliceCount - 1).toLong() * mtu
        if (tailLong !in 1L..mtu.toLong()) return null
        val tail = tailLong.toInt()

        var missingIdx = sliceCount * (sliceCount - 1) / 2
        for ((idx, bytes) in slices) {
            if (idx !in 0 until sliceCount || bytes.size != (if (idx == sliceCount - 1) tail else mtu)) return null
            missingIdx -= idx
        }
        if (missingIdx !in 0 until sliceCount) return null

        val expectedMissingLen = if (missingIdx == sliceCount - 1) tail else mtu
        val missingOffset = missingIdx * mtu
        val out = ByteArray(origLen)
        System.arraycopy(parity, 4, out, missingOffset, expectedMissingLen)

        for ((idx, data) in slices) {
            val dataLen = data.size
            System.arraycopy(data, 0, out, idx * mtu, dataLen)
            val lim = if (dataLen < expectedMissingLen) dataLen else expectedMissingLen
            xorInto(out, missingOffset, data, lim)
        }
        return out
    }

    internal fun reassembleCompleteArray(
        slices: Array<ByteArray?>,
        sliceCount: Int,
        totalLen: Int
    ): ByteArray {
        val out = ByteArray(totalLen)
        var pos = 0
        for (i in 0 until sliceCount) {
            val s = slices[i]!!
            System.arraycopy(s, 0, out, pos, s.size)
            pos += s.size
        }
        return out
    }

    internal fun reassembleRecoveredArray(
        slices: Array<ByteArray?>,
        missingIdx: Int,
        parity: ByteArray,
        sliceCount: Int
    ): ByteArray? {
        if (sliceCount !in 2..MAX_SLICES || missingIdx !in 0 until sliceCount || parity.size < 4) return null
        val origLen = readIntBE(parity, 0)
        val mtu = parity.size - 4
        if (!validStride(mtu)) return null
        val tailLong = origLen.toLong() - (sliceCount - 1).toLong() * mtu
        if (tailLong !in 1L..mtu.toLong()) return null
        val tail = tailLong.toInt()

        for (i in 0 until sliceCount) {
            if (i == missingIdx) continue
            val bytes = slices[i] ?: return null
            val expected = if (i == sliceCount - 1) tail else mtu
            if (bytes.size != expected) return null
        }

        val expectedMissingLen = if (missingIdx == sliceCount - 1) tail else mtu
        val recovered = parity.copyOfRange(4, parity.size)
        for (i in 0 until sliceCount) {
            if (i == missingIdx) continue
            val data = slices[i]!!
            val lim = minOf(data.size, recovered.size)
            for (j in 0 until lim) {
                recovered[j] = (recovered[j].toInt() xor data[j].toInt()).toByte()
            }
        }
        val out = ByteArray(origLen)
        var pos = 0
        for (i in 0 until sliceCount) {
            val data = if (i == missingIdx) recovered else slices[i]!!
            val len = if (i == missingIdx) expectedMissingLen else data.size
            System.arraycopy(data, 0, out, pos, len)
            pos += len
        }
        return out
    }

    private fun xorInto(dst: ByteArray, dstOffset: Int, src: ByteArray, length: Int) {
        for (j in 0 until length) {
            dst[dstOffset + j] = (dst[dstOffset + j].toInt() xor src[j].toInt()).toByte()
        }
    }
}

internal fun readIntBE(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 24) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
        (bytes[offset + 3].toInt() and 0xFF)

internal fun writeIntBE(bytes: ByteArray, offset: Int, value: Int) {
    bytes[offset] = (value ushr 24).toByte()
    bytes[offset + 1] = (value ushr 16).toByte()
    bytes[offset + 2] = (value ushr 8).toByte()
    bytes[offset + 3] = value.toByte()
}

internal fun readUShortBE(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 8) or
        (bytes[offset + 1].toInt() and 0xFF)

internal fun writeUShortBE(bytes: ByteArray, offset: Int, value: Int) {
    bytes[offset] = (value ushr 8).toByte()
    bytes[offset + 1] = value.toByte()
}

internal fun readU48BE(bytes: ByteArray, offset: Int): Long =
    ((bytes[offset].toLong() and 0xFF) shl 40) or
        ((bytes[offset + 1].toLong() and 0xFF) shl 32) or
        ((bytes[offset + 2].toLong() and 0xFF) shl 24) or
        ((bytes[offset + 3].toLong() and 0xFF) shl 16) or
        ((bytes[offset + 4].toLong() and 0xFF) shl 8) or
        (bytes[offset + 5].toLong() and 0xFF)