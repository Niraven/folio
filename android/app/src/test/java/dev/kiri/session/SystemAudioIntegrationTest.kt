package dev.kiri.session

import dev.kiri.protocol.*
import org.junit.Assert.*
import org.junit.Test

class SystemAudioIntegrationTest {
    @Test fun controlUsesHostWireContract() {
        for (enabled in listOf(false, true)) {
            val frame = systemAudioControl(enabled, 42, 9)
            val bytes = frame.encode()
            assertEquals(19, bytes.size)
            assertEquals(0x70, bytes[4].toInt())
            assertEquals(if (enabled) 1 else 0, bytes[18].toInt())
            assertEquals(frame, ControlFrame.decode(bytes)?.first)
        }
        assertEquals(1, ControlType.entries.count { it.code == 0x70.toByte() })
    }

    @Test fun packetAdmissionRequiresCurrentActiveLayoutAndNoMic() {
        val state = SessionTelemetry(connected = true, activeLayoutRev = 42, decodedLayoutRev = 42,
            renderedFrames = 1, audioPlaying = true)
        val packet = MediaPacket(MediaKind.AUDIO_DOWN, 0, 42, 1, 0, 1, 1, byteArrayOf(1, 2))
        assertTrue(acceptsSystemAudio(state, packet))
        assertFalse(acceptsSystemAudio(state.copy(connected = false), packet))
        assertFalse(acceptsSystemAudio(state.copy(audioPlaying = false), packet))
        assertFalse(acceptsSystemAudio(state.copy(micTransmitting = true), packet))
        assertFalse(acceptsSystemAudio(state.copy(renderedFrames = 0), packet))
        assertFalse(acceptsSystemAudio(state.copy(videoStalled = true), packet))
        assertFalse(acceptsSystemAudio(state.copy(decodedLayoutRev = 41), packet))
        assertFalse(acceptsSystemAudio(state, packet.copy(layoutRev = 41)))
        assertFalse(acceptsSystemAudio(state, packet.copy(sliceCount = 2)))
        assertFalse(acceptsSystemAudio(state, packet.copy(sliceIdx = 1)))
        assertFalse(acceptsSystemAudio(state, packet.copy(kind = MediaKind.AUDIO_UP)))
    }
}