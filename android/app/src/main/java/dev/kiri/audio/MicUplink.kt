package dev.kiri.audio

import dev.kiri.protocol.KiriWire
import dev.kiri.protocol.MediaKind
import dev.kiri.protocol.MediaPacket
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger

/** Dedicated companion socket; never changes the session's video peer. */
internal class MicUplink(host: InetAddress, private val sequence: AtomicInteger) : AutoCloseable {
    private val socket = DatagramSocket()
    private val destination = java.net.InetSocketAddress(host, KiriWire.AUDIO_UP_PORT)

    fun send(payload: ByteArray, timestampUs: Long): Boolean {
        // Swift accepts only single 20 ms PCM16/16 kHz mono frames.
        if (payload.size != 640) return false
        val packet = MediaPacket(MediaKind.AUDIO_UP, 0, 0, sequence.incrementAndGet(), 0, 1, timestampUs, payload).encode()
        return try {
            socket.send(DatagramPacket(packet, packet.size, destination))
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun close() = socket.close()
}