package dev.kiri.audio

import dev.kiri.protocol.KiriWire
import dev.kiri.protocol.MediaKind
import dev.kiri.protocol.MediaPacket
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

enum class MicRoute { OFF, STARTING, ROUTED, LOST, TIMEOUT }

/** Dedicated companion socket; never changes the session's video peer. */
internal class MicUplink(host: InetAddress, private val sequence: AtomicInteger) : AutoCloseable {
    private val socket = DatagramSocket()
    private val destination = InetSocketAddress(host, KiriWire.AUDIO_UP_PORT)
    private val openedAtNs = System.nanoTime()
    private data class Sent(val seq: Int, val timestamp: Int, val sentAtNs: Long)
    private val recent = arrayOfNulls<Sent>(32) // 20 ms frames, more than one freshness window
    @Volatile private var lastAckedSendNs: Long? = null

    init {
        Thread(::receiveAcks, "kiri-mic-ack").apply { isDaemon = true }.start()
    }

    @Synchronized
    fun send(payload: ByteArray, timestampUs: Long): Boolean {
        // Swift accepts only single 20 ms PCM16/16 kHz mono frames.
        if (payload.size != 640) return false
        val seq = sequence.incrementAndGet()
        val packet = MediaPacket(MediaKind.AUDIO_UP, 0, 0, seq, 0, 1, timestampUs, payload).encode()
        return try {
            val sentAt = System.nanoTime()
            socket.send(DatagramPacket(packet, packet.size, destination))
            recent[seq and 31] = Sent(seq, timestampUs.toInt(), sentAt)
            true
        } catch (_: IOException) {
            false
        }
    }

    fun hasFreshRoute(nowNs: Long = System.nanoTime()): Boolean =
        !socket.isClosed && lastAckedSendNs?.let { nowNs - it in 0 until FRESH_NS } == true

    fun routeState(nowNs: Long = System.nanoTime()): MicRoute = when {
        socket.isClosed -> MicRoute.OFF
        hasFreshRoute(nowNs) -> MicRoute.ROUTED
        lastAckedSendNs != null -> MicRoute.LOST
        nowNs - openedAtNs >= ROUTE_TIMEOUT_NS -> MicRoute.TIMEOUT
        else -> MicRoute.STARTING
    }

    private fun receiveAcks() {
        // One extra byte makes truncated oversized datagrams distinguishable from exact ACKs.
        val buffer = ByteBuffer.allocate(13)
        val packet = DatagramPacket(buffer.array(), buffer.capacity())
        try {
            while (!socket.isClosed) {
                packet.length = buffer.capacity()
                socket.receive(packet)
                if (!matchesAckPeer(packet.socketAddress, destination) || packet.length != 12 || buffer.getInt(0) != 0x464D4131) continue
                val seq = buffer.getInt(4)
                val timestamp = buffer.getInt(8)
                synchronized(this) {
                    val sent = recent[seq and 31] ?: return@synchronized
                    val previous = lastAckedSendNs
                    // Use the echoed frame's age, not arrival time; duplicates cannot extend it.
                    if (sent.seq == seq && sent.timestamp == timestamp &&
                        System.nanoTime() - sent.sentAtNs in 0 until FRESH_NS &&
                        (previous == null || sent.sentAtNs - previous > 0)) {
                        lastAckedSendNs = sent.sentAtNs
                    }
                }
            }
        } catch (_: IOException) {
            // A closed or unavailable ACK path never confirms routing; plain PCM can still flow.
        }
    }

    override fun close() = socket.close()

    companion object {
        fun matchesAckPeer(source: SocketAddress, destination: InetSocketAddress): Boolean =
            source == destination

        private const val FRESH_NS = 350_000_000L
        const val ROUTE_TIMEOUT_NS = 2_000_000_000L
    }
}