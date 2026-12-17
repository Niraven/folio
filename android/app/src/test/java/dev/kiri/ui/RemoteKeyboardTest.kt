package dev.kiri.ui

import dev.kiri.protocol.ControlFrame
import dev.kiri.protocol.ControlType
import dev.kiri.session.SessionTelemetry
import dev.kiri.session.canDictate
import org.junit.Assert.*
import org.junit.Test

class RemoteKeyboardTest {
    @Test fun finalTextUsesKeyboardWireFormat() {
        val frames = textKeys("é 😀").mapIndexed { i, key ->
            ControlFrame.decode(DeckWire.keyFrame(key, 7, i).encode())!!.first
        }
        assertEquals(6, frames.size)
        assertTrue(frames.all { it.type == ControlType.INPUT_KEY && it.layoutRev == 7 })
        frames.chunked(2).zip(listOf("é", " ", "😀")).forEach { (pair, char) ->
            assertArrayEquals(byteArrayOf(0, 0, 0, 0, 1) + char.toByteArray(), pair.first().payload)
            assertArrayEquals(ByteArray(5), pair.last().payload)
        }
    }

    @Test fun dictationRequiresSameLiveSessionAndLayout() {
        val start = SessionTelemetry(connected = true, connectionId = 3, renderedFrames = 1,
            activeLayoutRev = 7, decodedLayoutRev = 7)
        assertTrue(canDictate(start, start, 100, 101))
        assertFalse(canDictate(start, start, 0, 101))
        assertFalse(canDictate(start, start, 100, 3_000_000_100L))
        for (state in listOf(start.copy(connected = false), start.copy(connectionId = 4),
            start.copy(videoStalled = true), start.copy(micTransmitting = true),
            start.copy(activeLayoutRev = 8, decodedLayoutRev = 8), start.copy(decodedLayoutRev = 6))) {
            assertFalse(canDictate(start, state, 100, 101))
        }
    }

    @Test fun unicodeTextUsesPairedEvents() {
        val keys = textKeys("Aé😀")
        assertEquals(6, keys.size)
        assertEquals(listOf("A", "é", "😀"), keys.filter { it.isDown }.map { it.text })
        keys.chunked(2).forEach { pair ->
            assertTrue(pair[0].isDown)
            assertFalse(pair[1].isDown)
            assertNull(pair[1].text)
            assertEquals(0, pair[0].keycode)
        }
    }

    @Test fun emptyTextSendsNothing() {
        assertTrue(textKeys("").isEmpty())
    }

    @Test fun modifierChordsCarryMaskOnDownAndUp() {
        val chord = specialKeyChord(DeckKeycode.TAB, DeckModifier.CMD)
        assertEquals(2, chord.size)
        assertEquals(DeckKeycode.TAB, chord[0].keycode)
        assertEquals(DeckModifier.CMD, chord[0].modifiers)
        assertTrue(chord[0].isDown)
        assertFalse(chord[1].isDown)
        assertEquals(DeckModifier.CMD, chord[1].modifiers)
    }

    @Test fun textKeysCanCarryArmedModifiers() {
        val keys = textKeys("c", DeckModifier.CMD)
        assertEquals(2, keys.size)
        assertEquals(DeckModifier.CMD, keys[0].modifiers)
        assertEquals("c", keys[0].text)
    }
}