"""Pure-Python /dev/uinput kernel virtual input injector for Folio Linux Host.

Creates three clean virtual devices for libinput/Hyprland:
  1. Folio Virtual Pointer  (EV_ABS ABS_X/ABS_Y 0..65535 + buttons)
  2. Folio Virtual Mouse    (EV_REL X/Y/WHEEL/HWHEEL/HI_RES + buttons)
  3. Folio Virtual Keyboard (EV_KEY all mapped keys + modifiers)

Zero external Python dependencies; uses kernel uinput ioctls directly.
Tracks all held buttons & keys so release_all() guarantees zero stuck input.
"""

from __future__ import annotations

import fcntl
import logging
import os
import struct
import subprocess
import threading
import time
from typing import Dict, List, Optional, Set, Tuple

from hypr_windows import DesktopLayout
from keymap import (
    ALL_SUPPORTED_LINUX_KEYS,
    KEY_EQUAL,
    KEY_LEFTCTRL,
    KEY_MINUS,
    MOD_ALT_OPT,
    MOD_CMD_SUPER,
    MOD_CTRL,
    MODIFIER_MACOS_KEYCODES,
    map_macos_keycode,
    modifier_mask_to_linux_keys,
)
from kiri_wire import PointerEvent, PointerKind

log = logging.getLogger("folio.uinput")

# Linux input event types
EV_SYN = 0x00
EV_KEY = 0x01
EV_REL = 0x02
EV_ABS = 0x03

SYN_REPORT = 0

# Mouse buttons
BTN_LEFT = 0x110
BTN_RIGHT = 0x111
BTN_MIDDLE = 0x112

# Relative axes
REL_X = 0x00
REL_Y = 0x01
REL_HWHEEL = 0x06
REL_WHEEL = 0x08
REL_WHEEL_HI_RES = 0x0B
REL_HWHEEL_HI_RES = 0x0C

# Absolute axes
ABS_X = 0x00
ABS_Y = 0x01
ABS_MAX = 65535

# Bus type
BUS_VIRTUAL = 0x06

# uinput ioctl numbers (x86_64 / standard Linux asm-generic)
UI_DEV_CREATE = 0x5501
UI_DEV_DESTROY = 0x5502
UI_DEV_SETUP = 0x405C5503     # _IOW('U', 3, 92)
UI_ABS_SETUP = 0x401C5504     # _IOW('U', 4, 28)
UI_SET_EVBIT = 0x40045564     # _IOW('U', 100, 4)
UI_SET_KEYBIT = 0x40045565    # _IOW('U', 101, 4)
UI_SET_RELBIT = 0x40045566    # _IOW('U', 102, 4)
UI_SET_ABSBIT = 0x40045567    # _IOW('U', 103, 4)

_INPUT_EVENT = struct.Struct("llHHi")
_UINPUT_SETUP = struct.Struct("HHHH80sI")
_UINPUT_ABS_SETUP = struct.Struct("H2x6i")


class _UInputDevice:
    def __init__(self, fd: int, name: str) -> None:
        self.fd = fd
        self.name = name

    def emit(self, ev_type: int, code: int, value: int) -> None:
        now = time.time()
        sec = int(now)
        usec = int((now - sec) * 1_000_000)
        os.write(self.fd, _INPUT_EVENT.pack(sec, usec, ev_type, code, value))

    def syn(self) -> None:
        self.emit(EV_SYN, SYN_REPORT, 0)

    def close(self) -> None:
        if self.fd >= 0:
            try:
                fcntl.ioctl(self.fd, UI_DEV_DESTROY)
            except OSError:
                pass
            try:
                os.close(self.fd)
            except OSError:
                pass
            self.fd = -1


def _open_uinput_fd() -> int:
    return os.open("/dev/uinput", os.O_WRONLY | os.O_NONBLOCK)


def _create_abs_pointer() -> _UInputDevice:
    fd = _open_uinput_fd()
    try:
        fcntl.ioctl(fd, UI_SET_EVBIT, EV_KEY)
        fcntl.ioctl(fd, UI_SET_EVBIT, EV_ABS)
        for btn in (BTN_LEFT, BTN_RIGHT, BTN_MIDDLE):
            fcntl.ioctl(fd, UI_SET_KEYBIT, btn)
        for axis in (ABS_X, ABS_Y):
            fcntl.ioctl(fd, UI_SET_ABSBIT, axis)
            abs_setup = _UINPUT_ABS_SETUP.pack(axis, 0, 0, ABS_MAX, 0, 0, 0)
            fcntl.ioctl(fd, UI_ABS_SETUP, abs_setup)
        setup = _UINPUT_SETUP.pack(
            BUS_VIRTUAL, 0x1D6B, 0xF010, 1, b"Folio Virtual Pointer".ljust(80, b"\x00"), 0
        )
        fcntl.ioctl(fd, UI_DEV_SETUP, setup)
        fcntl.ioctl(fd, UI_DEV_CREATE)
        return _UInputDevice(fd, "Folio Virtual Pointer")
    except Exception:
        os.close(fd)
        raise


def _create_rel_mouse() -> _UInputDevice:
    fd = _open_uinput_fd()
    try:
        fcntl.ioctl(fd, UI_SET_EVBIT, EV_KEY)
        fcntl.ioctl(fd, UI_SET_EVBIT, EV_REL)
        for btn in (BTN_LEFT, BTN_RIGHT, BTN_MIDDLE):
            fcntl.ioctl(fd, UI_SET_KEYBIT, btn)
        for rel in (REL_X, REL_Y, REL_WHEEL, REL_HWHEEL, REL_WHEEL_HI_RES, REL_HWHEEL_HI_RES):
            fcntl.ioctl(fd, UI_SET_RELBIT, rel)
        setup = _UINPUT_SETUP.pack(
            BUS_VIRTUAL, 0x1D6B, 0xF011, 1, b"Folio Virtual Mouse".ljust(80, b"\x00"), 0
        )
        fcntl.ioctl(fd, UI_DEV_SETUP, setup)
        fcntl.ioctl(fd, UI_DEV_CREATE)
        return _UInputDevice(fd, "Folio Virtual Mouse")
    except Exception:
        os.close(fd)
        raise


def _create_keyboard() -> _UInputDevice:
    fd = _open_uinput_fd()
    try:
        fcntl.ioctl(fd, UI_SET_EVBIT, EV_KEY)
        for code in ALL_SUPPORTED_LINUX_KEYS:
            fcntl.ioctl(fd, UI_SET_KEYBIT, code)
        setup = _UINPUT_SETUP.pack(
            BUS_VIRTUAL, 0x1D6B, 0xF012, 1, b"Folio Virtual Keyboard".ljust(80, b"\x00"), 0
        )
        fcntl.ioctl(fd, UI_DEV_SETUP, setup)
        fcntl.ioctl(fd, UI_DEV_CREATE)
        return _UInputDevice(fd, "Folio Virtual Keyboard")
    except Exception:
        os.close(fd)
        raise


class UInputInjector:
    """Thread-safe Linux /dev/uinput injector with zero-stuck-keys guarantee."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._abs_dev: Optional[_UInputDevice] = None
        self._rel_dev: Optional[_UInputDevice] = None
        self._kbd_dev: Optional[_UInputDevice] = None
        self._layout: Optional[DesktopLayout] = None
        self._held_buttons: Set[Tuple[_UInputDevice, int]] = set()
        self._held_keys: Set[int] = set()
        self._phys_held_mods: Set[int] = set()
        self._synth_mods_by_key: Dict[int, List[int]] = {}
        self._rel_rem_x: float = 0.0
        self._rel_rem_y: float = 0.0
        self._scroll_rem_x: float = 0.0
        self._scroll_rem_y: float = 0.0
        self._wheel_rem_x: float = 0.0
        self._wheel_rem_y: float = 0.0
        self._last_scroll_time: float = 0.0
        self._ready: bool = False
        self._init_devices()

    def _init_devices(self) -> None:
        try:
            self._abs_dev = _create_abs_pointer()
            self._rel_dev = _create_rel_mouse()
            self._kbd_dev = _create_keyboard()
            self._ready = True
            log.info("Kernel /dev/uinput virtual devices ready (pointer, mouse, keyboard)")
        except OSError as exc:
            log.error("Failed to initialize /dev/uinput devices: %s", exc)
            self.close()

    @property
    def ready(self) -> bool:
        return self._ready

    def update_layout(self, layout: Optional[DesktopLayout]) -> None:
        with self._lock:
            self._layout = layout

    def close(self) -> None:
        with self._lock:
            self._release_all_locked()
            for dev in (self._abs_dev, self._rel_dev, self._kbd_dev):
                if dev is not None:
                    dev.close()
            self._abs_dev = None
            self._rel_dev = None
            self._kbd_dev = None
            self._ready = False

    def release_all(self) -> None:
        with self._lock:
            self._release_all_locked()

    def _release_all_locked(self) -> None:
        self._rel_rem_x = 0.0
        self._rel_rem_y = 0.0
        self._scroll_rem_x = 0.0
        self._scroll_rem_y = 0.0
        self._wheel_rem_x = 0.0
        self._wheel_rem_y = 0.0
        self._phys_held_mods.clear()
        self._synth_mods_by_key.clear()
        if self._held_buttons:
            touched_devs: Set[_UInputDevice] = set()
            for dev, btn in list(self._held_buttons):
                try:
                    dev.emit(EV_KEY, btn, 0)
                    touched_devs.add(dev)
                except OSError:
                    pass
            for dev in touched_devs:
                try:
                    dev.syn()
                except OSError:
                    pass
            self._held_buttons.clear()
        if self._kbd_dev is not None and self._held_keys:
            for key in list(self._held_keys):
                try:
                    self._kbd_dev.emit(EV_KEY, key, 0)
                except OSError:
                    pass
            try:
                self._kbd_dev.syn()
            except OSError:
                pass
            self._held_keys.clear()

    def _norm_to_abs(self, x_norm: float, y_norm: float) -> tuple[int, int]:
        xn = max(0.0, min(1.0, x_norm))
        yn = max(0.0, min(1.0, y_norm))
        layout = self._layout
        if layout is None:
            return (int(round(xn * ABS_MAX)), int(round(yn * ABS_MAX)))
        t = layout.target
        lx = t.logical_x + xn * t.logical_width
        ly = t.logical_y + yn * t.logical_height
        fx = max(0.0, min(1.0, (lx - layout.min_x) / layout.total_width))
        fy = max(0.0, min(1.0, (ly - layout.min_y) / layout.total_height))
        return (int(round(fx * ABS_MAX)), int(round(fy * ABS_MAX)))

    def _move_abs_locked(self, x_norm: float, y_norm: float) -> None:
        if self._abs_dev is None:
            return
        ax, ay = self._norm_to_abs(x_norm, y_norm)
        self._abs_dev.emit(EV_ABS, ABS_X, ax)
        self._abs_dev.emit(EV_ABS, ABS_Y, ay)
        self._abs_dev.syn()

    def inject_pointer(self, ev: PointerEvent) -> None:
        with self._lock:
            if not self._ready or self._rel_dev is None or self._abs_dev is None:
                return
            explicit = ev.x_norm >= 0.0 and ev.y_norm >= 0.0
            try:
                if ev.kind == PointerKind.MOVE_ABSOLUTE:
                    if explicit:
                        self._move_abs_locked(ev.x_norm, ev.y_norm)
                elif ev.kind == PointerKind.MOVE_RELATIVE:
                    self._rel_rem_x += ev.dx
                    self._rel_rem_y += ev.dy
                    dx = int(round(self._rel_rem_x))
                    dy = int(round(self._rel_rem_y))
                    self._rel_rem_x -= dx
                    self._rel_rem_y -= dy
                    if dx != 0 or dy != 0:
                        if dx != 0:
                            self._rel_dev.emit(EV_REL, REL_X, dx)
                        if dy != 0:
                            self._rel_dev.emit(EV_REL, REL_Y, dy)
                        self._rel_dev.syn()
                elif ev.kind in (PointerKind.LEFT_DOWN, PointerKind.RIGHT_DOWN):
                    btn = BTN_LEFT if ev.kind == PointerKind.LEFT_DOWN else BTN_RIGHT
                    if explicit:
                        ax, ay = self._norm_to_abs(ev.x_norm, ev.y_norm)
                        self._abs_dev.emit(EV_ABS, ABS_X, ax)
                        self._abs_dev.emit(EV_ABS, ABS_Y, ay)
                        self._abs_dev.emit(EV_KEY, btn, 1)
                        self._abs_dev.syn()
                        self._held_buttons.add((self._abs_dev, btn))
                    else:
                        self._rel_dev.emit(EV_KEY, btn, 1)
                        self._rel_dev.syn()
                        self._held_buttons.add((self._rel_dev, btn))
                elif ev.kind in (PointerKind.LEFT_UP, PointerKind.RIGHT_UP):
                    btn = BTN_LEFT if ev.kind == PointerKind.LEFT_UP else BTN_RIGHT
                    matching = [entry for entry in self._held_buttons if entry[1] == btn]
                    if matching:
                        for dev, held_btn in matching:
                            self._held_buttons.discard((dev, held_btn))
                            if explicit and dev is self._abs_dev:
                                ax, ay = self._norm_to_abs(ev.x_norm, ev.y_norm)
                                dev.emit(EV_ABS, ABS_X, ax)
                                dev.emit(EV_ABS, ABS_Y, ay)
                            dev.emit(EV_KEY, held_btn, 0)
                            dev.syn()
                        if explicit and not any(dev is self._abs_dev for dev, _ in matching):
                            self._move_abs_locked(ev.x_norm, ev.y_norm)
                    else:
                        if explicit:
                            ax, ay = self._norm_to_abs(ev.x_norm, ev.y_norm)
                            self._abs_dev.emit(EV_ABS, ABS_X, ax)
                            self._abs_dev.emit(EV_ABS, ABS_Y, ay)
                            self._abs_dev.emit(EV_KEY, btn, 0)
                            self._abs_dev.syn()
                        else:
                            self._rel_dev.emit(EV_KEY, btn, 0)
                            self._rel_dev.syn()
                elif ev.kind == PointerKind.SCROLL:
                    now = time.monotonic()
                    if now - self._last_scroll_time > 0.25:
                        self._scroll_rem_x = 0.0
                        self._scroll_rem_y = 0.0
                        self._wheel_rem_x = 0.0
                        self._wheel_rem_y = 0.0
                    self._last_scroll_time = now
                    # Folio sends pixel-scaled scroll deltas; 2.5x matches macOS natural scroll distance
                    self._scroll_rem_y += ev.dy * 2.5
                    self._scroll_rem_x += ev.dx * 2.5
                    hi_y = int(self._scroll_rem_y)
                    hi_x = int(self._scroll_rem_x)
                    self._scroll_rem_y -= hi_y
                    self._scroll_rem_x -= hi_x

                    emitted = False
                    if hi_y != 0:
                        self._rel_dev.emit(EV_REL, REL_WHEEL_HI_RES, hi_y)
                        self._wheel_rem_y += hi_y
                        detent_y = int(self._wheel_rem_y / 120.0)
                        if detent_y != 0:
                            self._wheel_rem_y -= detent_y * 120.0
                            self._rel_dev.emit(EV_REL, REL_WHEEL, detent_y)
                        emitted = True
                    if hi_x != 0:
                        # Linux horizontal wheel: positive is right
                        self._rel_dev.emit(EV_REL, REL_HWHEEL_HI_RES, -hi_x)
                        self._wheel_rem_x += -hi_x
                        detent_x = int(self._wheel_rem_x / 120.0)
                        if detent_x != 0:
                            self._wheel_rem_x -= detent_x * 120.0
                            self._rel_dev.emit(EV_REL, REL_HWHEEL, detent_x)
                        emitted = True
                    if emitted:
                        self._rel_dev.syn()
                elif ev.kind == PointerKind.PINCH:
                    zoom_key = KEY_EQUAL if ev.dy >= 0 else KEY_MINUS
                    if self._kbd_dev is not None:
                        ctrl_already_held = KEY_LEFTCTRL in self._held_keys
                        if not ctrl_already_held:
                            self._kbd_dev.emit(EV_KEY, KEY_LEFTCTRL, 1)
                        self._kbd_dev.emit(EV_KEY, zoom_key, 1)
                        self._kbd_dev.syn()
                        self._kbd_dev.emit(EV_KEY, zoom_key, 0)
                        if not ctrl_already_held:
                            self._kbd_dev.emit(EV_KEY, KEY_LEFTCTRL, 0)
                        self._kbd_dev.syn()
            except OSError as exc:
                log.warning("uinput pointer emit failed: %s", exc)

    def inject_key(
        self,
        keycode: int,
        modifiers: int,
        is_down: bool,
        utf8_text: Optional[str] = None,
    ) -> None:
        # Pure Unicode text injection fallback via wtype when keycode is unmapped or
        # when non-ASCII text arrives without Ctrl/Alt/Super chords.
        has_shortcut_mod = bool(modifiers & (MOD_CMD_SUPER | MOD_ALT_OPT | MOD_CTRL))
        linux_key = map_macos_keycode(keycode)

        if (
            utf8_text
            and is_down
            and not has_shortcut_mod
            and (linux_key is None or any(ord(ch) > 127 for ch in utf8_text))
        ):
            self._type_utf8_wtype(utf8_text)
            return

        if linux_key is None:
            return

        with self._lock:
            if not self._ready or self._kbd_dev is None:
                return
            is_mod_key = keycode in MODIFIER_MACOS_KEYCODES
            try:
                if is_down:
                    if is_mod_key:
                        self._phys_held_mods.add(linux_key)
                    elif modifiers != 0:
                        wanted_mods = modifier_mask_to_linux_keys(modifiers)
                        non_phys_mods = [m for m in wanted_mods if m not in self._phys_held_mods]
                        if non_phys_mods:
                            for m in non_phys_mods:
                                if m not in self._held_keys:
                                    self._kbd_dev.emit(EV_KEY, m, 1)
                                    self._held_keys.add(m)
                            existing = self._synth_mods_by_key.get(linux_key)
                            if existing is not None:
                                for m in non_phys_mods:
                                    if m not in existing:
                                        existing.append(m)
                            else:
                                self._synth_mods_by_key[linux_key] = list(non_phys_mods)
                    self._kbd_dev.emit(EV_KEY, linux_key, 1)
                    self._held_keys.add(linux_key)
                    self._kbd_dev.syn()
                else:
                    released_keys = [linux_key]
                    self._kbd_dev.emit(EV_KEY, linux_key, 0)
                    synth_mods = self._synth_mods_by_key.get(linux_key, [])
                    if synth_mods:
                        still_needed = {
                            m
                            for k, mods in self._synth_mods_by_key.items()
                            if k != linux_key
                            for m in mods
                        }
                        for m in reversed(synth_mods):
                            if (
                                m not in still_needed
                                and m not in self._phys_held_mods
                                and m in self._held_keys
                            ):
                                self._kbd_dev.emit(EV_KEY, m, 0)
                                released_keys.append(m)
                    self._kbd_dev.syn()
                    self._synth_mods_by_key.pop(linux_key, None)
                    if is_mod_key:
                        self._phys_held_mods.discard(linux_key)
                    for k in released_keys:
                        self._held_keys.discard(k)
            except OSError as exc:
                log.warning("uinput key emit failed: %s", exc)

    @staticmethod
    def _reap_process(proc: subprocess.Popen[bytes]) -> None:
        try:
            proc.wait()
        except Exception:
            pass

    @classmethod
    def _type_utf8_wtype(cls, text: str) -> None:
        try:
            proc = subprocess.Popen(
                ["wtype", "--", text],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            threading.Thread(target=cls._reap_process, args=(proc,), daemon=True).start()
        except OSError as exc:
            log.warning("wtype fallback failed: %s", exc)
