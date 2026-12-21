"""macOS / Folio virtual keycode to Linux evdev KEY_* translation table."""

from __future__ import annotations

from typing import Dict, List, Set

# Linux input-event-codes.h constants
KEY_ESC = 1
KEY_1 = 2
KEY_2 = 3
KEY_3 = 4
KEY_4 = 5
KEY_5 = 6
KEY_6 = 7
KEY_7 = 8
KEY_8 = 9
KEY_9 = 10
KEY_0 = 11
KEY_MINUS = 12
KEY_EQUAL = 13
KEY_BACKSPACE = 14
KEY_TAB = 15
KEY_Q = 16
KEY_W = 17
KEY_E = 18
KEY_R = 19
KEY_T = 20
KEY_Y = 21
KEY_U = 22
KEY_I = 23
KEY_O = 24
KEY_P = 25
KEY_LEFTBRACE = 26
KEY_RIGHTBRACE = 27
KEY_ENTER = 28
KEY_LEFTCTRL = 29
KEY_A = 30
KEY_S = 31
KEY_D = 32
KEY_F = 33
KEY_G = 34
KEY_H = 35
KEY_J = 36
KEY_K = 37
KEY_L = 38
KEY_SEMICOLON = 39
KEY_APOSTROPHE = 40
KEY_GRAVE = 41
KEY_LEFTSHIFT = 42
KEY_BACKSLASH = 43
KEY_Z = 44
KEY_X = 45
KEY_C = 46
KEY_V = 47
KEY_B = 48
KEY_N = 49
KEY_M = 50
KEY_COMMA = 51
KEY_DOT = 52
KEY_SLASH = 53
KEY_RIGHTSHIFT = 54
KEY_KPASTERISK = 55
KEY_LEFTALT = 56
KEY_SPACE = 57
KEY_CAPSLOCK = 58
KEY_F1 = 59
KEY_F2 = 60
KEY_F3 = 61
KEY_F4 = 62
KEY_F5 = 63
KEY_F6 = 64
KEY_F7 = 65
KEY_F8 = 66
KEY_F9 = 67
KEY_F10 = 68
KEY_KP7 = 71
KEY_KP8 = 72
KEY_KP9 = 73
KEY_KPMINUS = 74
KEY_KP4 = 75
KEY_KP5 = 76
KEY_KP6 = 77
KEY_KPPLUS = 78
KEY_KP1 = 79
KEY_KP2 = 80
KEY_KP3 = 81
KEY_KP0 = 82
KEY_KPDOT = 83
KEY_F11 = 87
KEY_F12 = 88
KEY_KPENTER = 96
KEY_RIGHTCTRL = 97
KEY_KPSLASH = 98
KEY_RIGHTALT = 100
KEY_HOME = 102
KEY_UP = 103
KEY_PAGEUP = 104
KEY_LEFT = 105
KEY_RIGHT = 106
KEY_END = 107
KEY_DOWN = 108
KEY_PAGEDOWN = 109
KEY_INSERT = 110
KEY_DELETE = 111
KEY_MUTE = 113
KEY_VOLUMEDOWN = 114
KEY_VOLUMEUP = 115
KEY_LEFTMETA = 125
KEY_RIGHTMETA = 126

# Folio / macOS modifier bitmask (InputInjector.swift)
MOD_CMD_SUPER = 1 << 0   # Cmd / Super
MOD_ALT_OPT = 1 << 1     # Option / Alt
MOD_CTRL = 1 << 2        # Control
MOD_SHIFT = 1 << 3       # Shift

# Apple Carbon kVK_* -> Linux KEY_*
MACOS_TO_LINUX_KEY: Dict[int, int] = {
    # Letters A-Z
    0: KEY_A,
    1: KEY_S,
    2: KEY_D,
    3: KEY_F,
    4: KEY_H,
    5: KEY_G,
    6: KEY_Z,
    7: KEY_X,
    8: KEY_C,
    9: KEY_V,
    11: KEY_B,
    12: KEY_Q,
    13: KEY_W,
    14: KEY_E,
    15: KEY_R,
    16: KEY_Y,
    17: KEY_T,
    31: KEY_O,
    32: KEY_U,
    34: KEY_I,
    35: KEY_P,
    37: KEY_L,
    38: KEY_J,
    40: KEY_K,
    45: KEY_N,
    46: KEY_M,
    # Digits 0-9
    18: KEY_1,
    19: KEY_2,
    20: KEY_3,
    21: KEY_4,
    22: KEY_6,
    23: KEY_5,
    25: KEY_9,
    26: KEY_7,
    28: KEY_8,
    29: KEY_0,
    # Punctuation
    24: KEY_EQUAL,
    27: KEY_MINUS,
    30: KEY_RIGHTBRACE,
    33: KEY_LEFTBRACE,
    39: KEY_APOSTROPHE,
    41: KEY_SEMICOLON,
    42: KEY_BACKSLASH,
    43: KEY_COMMA,
    44: KEY_SLASH,
    47: KEY_DOT,
    50: KEY_GRAVE,
    # Control / Editing
    36: KEY_ENTER,
    48: KEY_TAB,
    49: KEY_SPACE,
    51: KEY_BACKSPACE,
    53: KEY_ESC,
    117: KEY_DELETE,
    # Modifiers
    54: KEY_RIGHTMETA,
    55: KEY_LEFTMETA,   # Super / Launcher
    56: KEY_LEFTSHIFT,
    57: KEY_CAPSLOCK,
    58: KEY_LEFTALT,
    59: KEY_LEFTCTRL,
    60: KEY_RIGHTSHIFT,
    61: KEY_RIGHTALT,   # Right Alt / Voxtype
    62: KEY_RIGHTCTRL,
    # Navigation & Arrows
    115: KEY_HOME,
    116: KEY_PAGEUP,
    119: KEY_END,
    121: KEY_PAGEDOWN,
    123: KEY_LEFT,
    124: KEY_RIGHT,
    125: KEY_DOWN,
    126: KEY_UP,
    # Function keys
    122: KEY_F1,
    120: KEY_F2,
    99: KEY_F3,
    118: KEY_F4,
    96: KEY_F5,
    97: KEY_F6,
    98: KEY_F7,
    100: KEY_F8,
    101: KEY_F9,
    109: KEY_F10,
    103: KEY_F11,
    111: KEY_F12,
    # Media
    72: KEY_VOLUMEUP,
    73: KEY_VOLUMEDOWN,
    74: KEY_MUTE,
    # Numpad
    65: KEY_KPDOT,
    67: KEY_KPASTERISK,
    69: KEY_KPPLUS,
    75: KEY_KPSLASH,
    76: KEY_KPENTER,
    78: KEY_KPMINUS,
    82: KEY_KP0,
    83: KEY_KP1,
    84: KEY_KP2,
    85: KEY_KP3,
    86: KEY_KP4,
    87: KEY_KP5,
    88: KEY_KP6,
    89: KEY_KP7,
    91: KEY_KP8,
    92: KEY_KP9,
}

MODIFIER_MACOS_KEYCODES: Set[int] = {54, 55, 56, 58, 59, 60, 61, 62}
MODIFIER_LINUX_KEYCODES: Set[int] = {
    KEY_LEFTMETA,
    KEY_RIGHTMETA,
    KEY_LEFTSHIFT,
    KEY_RIGHTSHIFT,
    KEY_LEFTALT,
    KEY_RIGHTALT,
    KEY_LEFTCTRL,
    KEY_RIGHTCTRL,
}

ALL_SUPPORTED_LINUX_KEYS: List[int] = sorted(
    set(MACOS_TO_LINUX_KEY.values()) | MODIFIER_LINUX_KEYCODES | {KEY_INSERT}
)


def map_macos_keycode(keycode: int) -> int | None:
    """Translates a macOS/Folio virtual keycode to a Linux evdev KEY_* code."""
    return MACOS_TO_LINUX_KEY.get(keycode)


def modifier_mask_to_linux_keys(mask: int) -> List[int]:
    """Translates Folio modifier bitmask (Cmd/Super, Alt, Ctrl, Shift) to Linux keys."""
    keys: List[int] = []
    if mask & MOD_CTRL:
        keys.append(KEY_LEFTCTRL)
    if mask & MOD_SHIFT:
        keys.append(KEY_LEFTSHIFT)
    if mask & MOD_ALT_OPT:
        keys.append(KEY_LEFTALT)
    if mask & MOD_CMD_SUPER:
        keys.append(KEY_LEFTMETA)
    return keys
