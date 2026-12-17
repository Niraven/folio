package dev.kiri.protocol

import org.junit.Assert.*
import org.junit.Test

class HostControlReaderTest {
    @Test fun fragmentedAndCoalescedHostRepliesAfterRawTcpFallback() {
        val reader = HostControlReader()
        val video = MediaPacket(MediaKind.VIDEO_SLICE, 3, 7, 9, 1, 30, 1234L, byteArrayOf(1, 2)).encode()
        val pong = ControlFrame(ControlType.HEARTBEAT_PONG, seq = 9)
        val agent = ControlFrame(ControlType.AGENT_STATE, payload = "Paused".toByteArray())
        val wire = video + pong.encode() + agent.encode()
        assertTrue(reader.read(wire, 12).isEmpty())
        assertEquals(listOf(pong, agent), reader.read(wire.copyOfRange(12, wire.size)))
    }
}