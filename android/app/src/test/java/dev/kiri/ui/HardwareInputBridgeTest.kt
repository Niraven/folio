package dev.kiri.ui

import android.view.KeyEvent
import org.junit.Assert.*
import org.junit.Test

class HardwareInputBridgeTest {

    @Test fun mapsLettersWithPrintableTextOnDownOnly() {
        val down = HardwareInputBridge.mapAndroidKeyEvent(
            keyCode = KeyEvent.KEYCODE_A,
            metaState = 0,
            unicodeChar = 'a'.code,
            isDown = true
        )
        assertNotNull(down)
        assertEquals(DeckKeycode.A, down!!.keycode)
        assertEquals(DeckModifier.NONE, down.modifiers)
        assertTrue(down.isDown)
        assertEquals("a", down.text)

        val up = HardwareInputBridge.mapAndroidKeyEvent(
            keyCode = KeyEvent.KEYCODE_A,
            metaState = 0,
            unicodeChar = 'a'.code,
            isDown = false
        )
        assertNotNull(up)
        assertEquals(DeckKeycode.A, up!!.keycode)
        assertFalse(up.isDown)
        assertNull(up.text)
    }

    @Test fun mapsShiftedLetterWithShiftModifierAndUppercaseText() {
        val shifted = HardwareInputBridge.mapAndroidKeyEvent(
            keyCode = KeyEvent.KEYCODE_Z,
            metaState = KeyEvent.META_SHIFT_ON,
            unicodeChar = 'Z'.code,
            isDown = true
        )
        assertNotNull(shifted)
        assertEquals(DeckKeycode.Z, shifted!!.keycode)
        assertEquals(DeckModifier.SHIFT, shifted.modifiers)
        assertEquals("Z", shifted.text)
    }

    @Test fun mapsCmdCWithoutUnicodeText() {
        val cmdC = HardwareInputBridge.mapAndroidKeyEvent(
            keyCode = KeyEvent.KEYCODE_C,
            metaState = KeyEvent.META_META_ON,
            unicodeChar = 'c'.code,
            isDown = true
        )
        assertNotNull(cmdC)
        assertEquals(DeckKeycode.C, cmdC!!.keycode)
        assertEquals(DeckModifier.CMD, cmdC.modifiers)
        assertTrue(cmdC.isDown)
        assertNull(cmdC.text)
    }

    @Test fun mapsCtrlShiftTWithoutUnicodeText() {
        val chord = HardwareInputBridge.mapAndroidKeyEvent(
            keyCode = KeyEvent.KEYCODE_T,
            metaState = KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON,
            unicodeChar = 'T'.code,
            isDown = true
        )
        assertNotNull(chord)
        assertEquals(DeckKeycode.T, chord!!.keycode)
        assertEquals(DeckModifier.CTRL or DeckModifier.SHIFT, chord.modifiers)
        assertNull(chord.text)
    }

    @Test fun mapsArrowsEscTabAndNavigationKeys() {
        val pairs = listOf(
            KeyEvent.KEYCODE_DPAD_LEFT to DeckKeycode.LEFT_ARROW,
            KeyEvent.KEYCODE_DPAD_RIGHT to DeckKeycode.RIGHT_ARROW,
            KeyEvent.KEYCODE_DPAD_UP to DeckKeycode.UP_ARROW,
            KeyEvent.KEYCODE_DPAD_DOWN to DeckKeycode.DOWN_ARROW,
            KeyEvent.KEYCODE_ESCAPE to DeckKeycode.ESC,
            KeyEvent.KEYCODE_TAB to DeckKeycode.TAB,
            KeyEvent.KEYCODE_ENTER to DeckKeycode.RETURN,
            KeyEvent.KEYCODE_DEL to DeckKeycode.DELETE,
            KeyEvent.KEYCODE_FORWARD_DEL to 117,
            KeyEvent.KEYCODE_MOVE_HOME to 115,
            KeyEvent.KEYCODE_MOVE_END to 119,
            KeyEvent.KEYCODE_PAGE_UP to 116,
            KeyEvent.KEYCODE_PAGE_DOWN to 121
        )
        for ((androidCode, expectedMacCode) in pairs) {
            val mapped = HardwareInputBridge.mapAndroidKeyEvent(
                keyCode = androidCode,
                metaState = 0,
                unicodeChar = 0,
                isDown = true
            )
            assertNotNull("Expected mapping for keyCode=$androidCode", mapped)
            assertEquals(expectedMacCode, mapped!!.keycode)
            assertNull(mapped.text)
        }
    }

    @Test fun mapsFunctionKeysAndCommonPunctuation() {
        val f1 = HardwareInputBridge.mapAndroidKeyEvent(KeyEvent.KEYCODE_F1, 0, 0, true)
        val f12 = HardwareInputBridge.mapAndroidKeyEvent(KeyEvent.KEYCODE_F12, 0, 0, true)
        assertEquals(122, f1?.keycode)
        assertEquals(111, f12?.keycode)

        val slash = HardwareInputBridge.mapAndroidKeyEvent(KeyEvent.KEYCODE_SLASH, 0, '/'.code, true)
        assertEquals(44, slash?.keycode)
        assertEquals("/", slash?.text)

        val grave = HardwareInputBridge.mapAndroidKeyEvent(KeyEvent.KEYCODE_GRAVE, 0, '`'.code, true)
        assertEquals(50, grave?.keycode)
        assertEquals("`", grave?.text)
    }

    @Test fun ignoresVolumeBackHomeAndSystemKeys() {
        val ignored = listOf(
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_HOME,
            KeyEvent.KEYCODE_APP_SWITCH,
            KeyEvent.KEYCODE_POWER
        )
        for (keyCode in ignored) {
            assertNull(
                "System keyCode=$keyCode must be ignored",
                HardwareInputBridge.mapAndroidKeyEvent(keyCode, 0, 0, isDown = true)
            )
        }
    }
}
