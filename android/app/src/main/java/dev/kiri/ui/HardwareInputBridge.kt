package dev.kiri.ui

import android.view.KeyCharacterMap
import android.view.KeyEvent

/**
 * Pure translation layer from physical Android [KeyEvent]s (Bluetooth / USB keyboards)
 * to Folio's wire [DeckKey] format (Apple Carbon virtual keycodes + modifier bitmask).
 */
object HardwareInputBridge {

    fun mapAndroidKeyEvent(
        keyCode: Int,
        metaState: Int,
        unicodeChar: Int,
        isDown: Boolean
    ): DeckKey? {
        if (isIgnoredSystemKey(keyCode)) return null
        val mappedCode = mapKeyCode(keyCode) ?: return null
        val modifiers = mapModifiers(metaState)

        val hasNonShiftMod = DeckModifier.has(modifiers, DeckModifier.CMD) ||
            DeckModifier.has(modifiers, DeckModifier.CTRL) ||
            DeckModifier.has(modifiers, DeckModifier.OPT)

        val text = if (isDown && !hasNonShiftMod && isPrintableUnicode(unicodeChar)) {
            String(Character.toChars(unicodeChar))
        } else {
            null
        }

        return DeckKey(
            keycode = mappedCode,
            modifiers = modifiers,
            isDown = isDown,
            text = text
        )
    }

    private fun isIgnoredSystemKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP,
        KeyEvent.KEYCODE_VOLUME_DOWN,
        KeyEvent.KEYCODE_VOLUME_MUTE,
        KeyEvent.KEYCODE_POWER,
        KeyEvent.KEYCODE_BACK,
        KeyEvent.KEYCODE_HOME,
        KeyEvent.KEYCODE_APP_SWITCH,
        KeyEvent.KEYCODE_SLEEP,
        KeyEvent.KEYCODE_WAKEUP,
        KeyEvent.KEYCODE_BRIGHTNESS_UP,
        KeyEvent.KEYCODE_BRIGHTNESS_DOWN,
        KeyEvent.KEYCODE_CAMERA,
        KeyEvent.KEYCODE_HEADSETHOOK -> true
        else -> false
    }

    private fun mapModifiers(metaState: Int): Int {
        var mask = DeckModifier.NONE
        if ((metaState and (KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON or KeyEvent.META_META_RIGHT_ON)) != 0) {
            mask = mask or DeckModifier.CMD
        }
        if ((metaState and (KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON or KeyEvent.META_CTRL_RIGHT_ON)) != 0) {
            mask = mask or DeckModifier.CTRL
        }
        if ((metaState and (KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON or KeyEvent.META_ALT_RIGHT_ON)) != 0) {
            mask = mask or DeckModifier.OPT
        }
        if ((metaState and (KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON or KeyEvent.META_SHIFT_RIGHT_ON)) != 0) {
            mask = mask or DeckModifier.SHIFT
        }
        return mask
    }

    private fun isPrintableUnicode(unicodeChar: Int): Boolean {
        if (unicodeChar <= 0) return false
        if ((unicodeChar and KeyCharacterMap.COMBINING_ACCENT) != 0) return false
        if (!Character.isValidCodePoint(unicodeChar)) return false
        return !Character.isISOControl(unicodeChar)
    }

    /** Maps Android `KeyEvent.KEYCODE_*` to Apple Carbon `kVK_*` virtual keycodes. */
    private fun mapKeyCode(keyCode: Int): Int? = when (keyCode) {
        // Letters A-Z
        KeyEvent.KEYCODE_A -> DeckKeycode.A
        KeyEvent.KEYCODE_S -> DeckKeycode.S
        KeyEvent.KEYCODE_D -> 2
        KeyEvent.KEYCODE_F -> DeckKeycode.F
        KeyEvent.KEYCODE_H -> 4
        KeyEvent.KEYCODE_G -> 5
        KeyEvent.KEYCODE_Z -> DeckKeycode.Z
        KeyEvent.KEYCODE_X -> DeckKeycode.X
        KeyEvent.KEYCODE_C -> DeckKeycode.C
        KeyEvent.KEYCODE_V -> DeckKeycode.V
        KeyEvent.KEYCODE_B -> 11
        KeyEvent.KEYCODE_Q -> DeckKeycode.Q
        KeyEvent.KEYCODE_W -> DeckKeycode.W
        KeyEvent.KEYCODE_E -> 14
        KeyEvent.KEYCODE_R -> 15
        KeyEvent.KEYCODE_Y -> 16
        KeyEvent.KEYCODE_T -> DeckKeycode.T
        KeyEvent.KEYCODE_O -> 31
        KeyEvent.KEYCODE_U -> 32
        KeyEvent.KEYCODE_I -> 34
        KeyEvent.KEYCODE_P -> DeckKeycode.P
        KeyEvent.KEYCODE_L -> 37
        KeyEvent.KEYCODE_J -> 38
        KeyEvent.KEYCODE_K -> 40
        KeyEvent.KEYCODE_N -> DeckKeycode.N
        KeyEvent.KEYCODE_M -> 46

        // Digits 0-9
        KeyEvent.KEYCODE_1 -> 18
        KeyEvent.KEYCODE_2 -> 19
        KeyEvent.KEYCODE_3 -> 20
        KeyEvent.KEYCODE_4 -> 21
        KeyEvent.KEYCODE_6 -> 22
        KeyEvent.KEYCODE_5 -> 23
        KeyEvent.KEYCODE_9 -> 25
        KeyEvent.KEYCODE_7 -> 26
        KeyEvent.KEYCODE_8 -> 28
        KeyEvent.KEYCODE_0 -> 29

        // Control & editing
        KeyEvent.KEYCODE_SPACE -> DeckKeycode.SPACE
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> DeckKeycode.RETURN
        KeyEvent.KEYCODE_DEL -> DeckKeycode.DELETE
        KeyEvent.KEYCODE_FORWARD_DEL -> 117
        KeyEvent.KEYCODE_TAB -> DeckKeycode.TAB
        KeyEvent.KEYCODE_ESCAPE -> DeckKeycode.ESC

        // Navigation & arrows
        KeyEvent.KEYCODE_MOVE_HOME -> 115
        KeyEvent.KEYCODE_PAGE_UP -> 116
        KeyEvent.KEYCODE_MOVE_END -> 119
        KeyEvent.KEYCODE_PAGE_DOWN -> 121
        KeyEvent.KEYCODE_DPAD_LEFT -> DeckKeycode.LEFT_ARROW
        KeyEvent.KEYCODE_DPAD_RIGHT -> DeckKeycode.RIGHT_ARROW
        KeyEvent.KEYCODE_DPAD_DOWN -> DeckKeycode.DOWN_ARROW
        KeyEvent.KEYCODE_DPAD_UP -> DeckKeycode.UP_ARROW

        // Function keys F1-F12
        KeyEvent.KEYCODE_F1 -> 122
        KeyEvent.KEYCODE_F2 -> 120
        KeyEvent.KEYCODE_F3 -> 99
        KeyEvent.KEYCODE_F4 -> 118
        KeyEvent.KEYCODE_F5 -> 96
        KeyEvent.KEYCODE_F6 -> 97
        KeyEvent.KEYCODE_F7 -> 98
        KeyEvent.KEYCODE_F8 -> 100
        KeyEvent.KEYCODE_F9 -> 101
        KeyEvent.KEYCODE_F10 -> 109
        KeyEvent.KEYCODE_F11 -> 103
        KeyEvent.KEYCODE_F12 -> 111

        // Common punctuation
        KeyEvent.KEYCODE_MINUS -> 27
        KeyEvent.KEYCODE_EQUALS -> 24
        KeyEvent.KEYCODE_LEFT_BRACKET -> 33
        KeyEvent.KEYCODE_RIGHT_BRACKET -> 30
        KeyEvent.KEYCODE_BACKSLASH -> 42
        KeyEvent.KEYCODE_SEMICOLON -> 41
        KeyEvent.KEYCODE_APOSTROPHE -> 39
        KeyEvent.KEYCODE_COMMA -> 43
        KeyEvent.KEYCODE_PERIOD -> 47
        KeyEvent.KEYCODE_SLASH -> 44
        KeyEvent.KEYCODE_GRAVE -> 50

        // Modifier keys themselves
        KeyEvent.KEYCODE_META_LEFT -> DeckKeycode.CMD_KEY
        KeyEvent.KEYCODE_META_RIGHT -> 54
        KeyEvent.KEYCODE_SHIFT_LEFT -> DeckKeycode.SHIFT_KEY
        KeyEvent.KEYCODE_SHIFT_RIGHT -> 60
        KeyEvent.KEYCODE_ALT_LEFT -> DeckKeycode.OPT_KEY
        KeyEvent.KEYCODE_ALT_RIGHT -> DeckKeycode.RIGHT_OPT_KEY
        KeyEvent.KEYCODE_CTRL_LEFT -> DeckKeycode.CTRL_KEY
        KeyEvent.KEYCODE_CTRL_RIGHT -> 62
        KeyEvent.KEYCODE_CAPS_LOCK -> 57

        else -> null
    }
}
