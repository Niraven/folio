package dev.kiri.audio

import dev.kiri.protocol.KiriWire
import dev.kiri.protocol.MediaKind
import dev.kiri.protocol.MediaPacket
import org.junit.Assert.*
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

class MicUplinkTest {
    @Test fun ackPeerMustMatchBothAddressAndPort() {
        val host = InetAddress.getByName("127.0.0.1")
        val port = KiriWire.AUDIO_UP_PORT
        val expected = InetSocketAddress(host, port)
        val wrongIp = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 2))

        assertFalse(MicUplink.matchesAckPeer(InetSocketAddress(wrongIp, port), expected))
        assertFalse(MicUplink.matchesAckPeer(InetSocketAddress(host, port + 1), expected))
        assertTrue(MicUplink.matchesAckPeer(InetSocketAddress(host, port), expected))
    }

    @Test fun routeRequiresFreshEchoFromTheCompanionOnThisSocket() {
        val host = InetAddress.getByName("127.0.0.1")
        DatagramSocket(InetSocketAddress(host, KiriWire.AUDIO_UP_PORT)).use { bridge ->
            DatagramSocket().use { wrongPort ->
                bridge.soTimeout = 1000
                val sequence = AtomicInteger()
                MicUplink(host, sequence).use { uplink ->
                    val timestampUs = 0x1_FEDC_BA98L
                    assertTrue(uplink.send(ByteArray(640), timestampUs))
                    val sent = receive(bridge)
                    val echo = ByteBuffer.allocate(12).putInt(0x464D4131).putInt(1)
                        .putInt(timestampUs.toInt()).array()
                    fun ack(source: DatagramSocket, bytes: ByteArray) {
                        source.send(DatagramPacket(bytes, bytes.size, sent.socketAddress))
                    }
                    ack(wrongPort, echo)
                    ack(bridge, echo.copyOf(13))
                    ack(bridge, echo.copyOf().apply { this[0] = 0 })
                    ack(bridge, echo.copyOf().apply { this[7] = 2 })
                    ack(bridge, echo.copyOf().apply { this[11] = 0 })
                    assertFalse(uplink.hasFreshRoute())
                    ack(bridge, echo)
                    val deadline = System.nanoTime() + 300_000_000L
                    while (!uplink.hasFreshRoute() && System.nanoTime() < deadline) Thread.sleep(2)
                    assertTrue(uplink.hasFreshRoute())
                    assertFalse(uplink.hasFreshRoute(System.nanoTime() + 1_000_000_000L))
                    MicUplink(host, sequence).use { next ->
                        assertTrue(next.send(ByteArray(640), timestampUs))
                        val nextFrame = receive(bridge)
                        bridge.send(DatagramPacket(echo, echo.size, nextFrame.socketAddress))
                        assertFalse(next.hasFreshRoute())
                    }
                }
            }
        }
    }

    @Test fun rejectsFramesTheSwiftReceiverCannotAccept() {
        val host = InetAddress.getByName("127.0.0.1")
        DatagramSocket(InetSocketAddress(host, KiriWire.AUDIO_UP_PORT)).use { receiver ->
            receiver.soTimeout = 150
            val sequence = AtomicInteger(0)
            MicUplink(host, sequence).use { uplink ->
                for (size in listOf(0, 2, 639, 641, 1400)) {
                    assertFalse(uplink.send(ByteArray(size), 100))
                }
                assertEquals(0, sequence.get())
                try { receive(receiver); fail("invalid frame transmitted") } catch (_: SocketTimeoutException) {}
                assertTrue(uplink.send(ByteArray(640), 101))
                assertEquals(1, MediaPacket.decode(receive(receiver).data)!!.frameSeq)
            }
        }
    }
    @Test fun pcmUsesCompanionPortAndDoesNotDisturbVideoSocket() {
        val host = InetAddress.getByName("127.0.0.1")
        DatagramSocket(InetSocketAddress(host, KiriWire.MEDIA_PORT)).use { video ->
            DatagramSocket(InetSocketAddress(host, KiriWire.AUDIO_UP_PORT)).use { audio ->
                DatagramSocket().use { session ->
                    video.soTimeout = 200
                    audio.soTimeout = 1000
                    session.connect(host, KiriWire.MEDIA_PORT)
                    val prime = MediaPacket(MediaKind.AUDIO_UP, 0, 0, 0, 0, 1, 42, byteArrayOf()).encode()
                    session.send(DatagramPacket(prime, prime.size))
                    val first = receive(video)
                    assertArrayEquals(prime, first.data.copyOf(first.length))
                    val pcm = ByteArray(640) { it.toByte() }
                    val seq = AtomicInteger(0)
                    val uplink = MicUplink(host, seq)
                    assertTrue(uplink.send(pcm, 1234))
                    val received = receive(audio)
                    val packet = MediaPacket.decode(received.data, received.length)!!
                    assertEquals(MediaKind.AUDIO_UP, packet.kind)
                    assertEquals(1, packet.frameSeq)
                    assertEquals(0, packet.sliceIdx)
                    assertEquals(1, packet.sliceCount)
                    assertEquals(1234L, packet.timestampUs)
                    assertArrayEquals(pcm, packet.payload)
                    assertNotEquals(first.port, received.port)
                    try { receive(video); fail("PCM leaked to media port") } catch (_: SocketTimeoutException) {}
                    uplink.close()
                    assertFalse(uplink.send(pcm, 1235))
                    session.send(DatagramPacket(prime, prime.size))
                    assertEquals(first.port, receive(video).port)
                    MicUplink(host, seq).use { restarted ->
                        assertTrue(restarted.send(pcm, 1236))
                        val next = receive(audio)
                        assertEquals(3, MediaPacket.decode(next.data, next.length)!!.frameSeq)
                    }
                }
            }
        }
    }

    private fun receive(socket: DatagramSocket): DatagramPacket =
        DatagramPacket(ByteArray(2048), 2048).also { socket.receive(it) }
}