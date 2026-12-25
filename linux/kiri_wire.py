"""Bit-exact KiriWire v1 binary protocol for the Folio Linux host.

Matches macos/Sources/KiriProtocol/KiriProtocol.swift byte-for-byte.
"""

from __future__ import annotations

import json
import struct
from dataclasses import dataclass
from enum import IntEnum, IntFlag
from typing import Dict, List, Optional

MAGIC: int = 0x4B495249  # "KIRI"
CONTROL_PORT: int = 7710
MEDIA_PORT: int = 7713
MAX_UDP_SLICE_PAYLOAD: int = 1360
# Fold video only: 1152 + 8 (striped FEC header) + 24 (Kiri) + 48 (IPv6/UDP) = 1232 <= 1280 IPv6 MTU.
FOLD_VIDEO_SLICE_PAYLOAD: int = 1152
CONTROL_HEADER_SIZE: int = 18
MEDIA_HEADER_SIZE: int = 24
MAX_CLIPBOARD_BYTES: int = 65_536

_CONTROL_HDR = struct.Struct("!IBBIII")
_RESIZE_BASE = struct.Struct("!HHHBB")
_POINTER_STRUCT = struct.Struct("!BffffH")
_KEY_BASE = struct.Struct("!HHB")
_STREAM_FEEDBACK_STRUCT = struct.Struct("!HHHHI")
_MEDIA_HDR_PREFIX = struct.Struct("!IBBIIHH")
_U32_BE = struct.Struct("!I")
_STRIPE_FEC_HDR = struct.Struct("!IHH")


class ControlType(IntEnum):
    HELLO = 0x01
    PAIR_ACK = 0x02
    RESIZE_DISPLAY = 0x10
    INPUT_POINTER = 0x11
    INPUT_KEY = 0x12
    RELEASE_ALL_INPUT = 0x13
    WINDOW_LIST_REQ = 0x20
    WINDOW_LIST_RESP = 0x21
    BRING_WINDOW = 0x22
    HEARTBEAT_PING = 0x30
    HEARTBEAT_PONG = 0x31
    REQUEST_IDR = 0x32
    AGENT_STATE = 0x40
    AGENT_PAUSE = 0x41
    AGENT_STOP = 0x42
    AGENT_STOP_ACK = 0x43
    CLIPBOARD_SYNC = 0x50
    STREAM_FEEDBACK = 0x51
    SYSTEM_AUDIO_ENABLE = 0x70


class MediaKind(IntEnum):
    VIDEO_SLICE = 0x01
    VIDEO_FEC_PARITY = 0x02
    AUDIO_DOWN = 0x03
    AUDIO_UP = 0x04


class MediaFlags(IntFlag):
    NONE = 0
    HEVC = 1 << 0
    KEYFRAME = 1 << 1
    SETTLED_STILL = 1 << 2
    OPUS = 1 << 3


class FoldPosture(IntEnum):
    COVER = 0
    UNFOLDED = 1
    FLEX_LAPTOP = 2
    SPLIT_SCREEN = 3
    EXTERNAL_MONITOR = 4


class PointerKind(IntEnum):
    MOVE_ABSOLUTE = 0
    LEFT_DOWN = 1
    LEFT_UP = 2
    RIGHT_DOWN = 3
    RIGHT_UP = 4
    SCROLL = 5
    PINCH = 6
    MOVE_RELATIVE = 7


@dataclass(slots=True)
class ControlFrame:
    type: ControlType
    flags: int = 0
    layout_rev: int = 0
    seq: int = 0
    payload: bytes = b""

    def encode(self) -> bytes:
        hdr = _CONTROL_HDR.pack(
            MAGIC,
            int(self.type),
            self.flags & 0xFF,
            self.layout_rev & 0xFFFFFFFF,
            self.seq & 0xFFFFFFFF,
            len(self.payload) & 0xFFFFFFFF,
        )
        return hdr + self.payload if self.payload else hdr

    @staticmethod
    def decode_from_buffer(buf: bytearray) -> Optional["ControlFrame"]:
        while len(buf) >= CONTROL_HEADER_SIZE:
            magic, raw_type, flags, rev, seq, payload_len = _CONTROL_HDR.unpack_from(buf, 0)
            if magic != MAGIC:
                del buf[0]
                continue
            try:
                ctype = ControlType(raw_type)
            except ValueError:
                del buf[:CONTROL_HEADER_SIZE]
                return None
            total = CONTROL_HEADER_SIZE + payload_len
            if len(buf) < total:
                return None
            payload = bytes(buf[CONTROL_HEADER_SIZE:total])
            del buf[:total]
            return ControlFrame(
                type=ctype,
                flags=flags,
                layout_rev=rev,
                seq=seq,
                payload=payload,
            )
        return None


@dataclass(slots=True)
class ResizeRequest:
    width_px: int
    height_px: int
    scale_x100: int
    fps: int
    posture: FoldPosture
    mirror: bool = False

    def encode(self) -> bytes:
        return _RESIZE_BASE.pack(
            self.width_px & 0xFFFF,
            self.height_px & 0xFFFF,
            self.scale_x100 & 0xFFFF,
            self.fps & 0xFF,
            int(self.posture),
        ) + bytes([1 if self.mirror else 0])

    @staticmethod
    def decode(data: bytes) -> Optional["ResizeRequest"]:
        if len(data) < 8:
            return None
        width_px, height_px, scale_x100, fps, raw_posture = _RESIZE_BASE.unpack_from(data, 0)
        try:
            posture = FoldPosture(raw_posture)
        except ValueError:
            return None
        mirror = len(data) > 8 and data[8] == 1
        return ResizeRequest(
            width_px=width_px,
            height_px=height_px,
            scale_x100=scale_x100,
            fps=fps,
            posture=posture,
            mirror=mirror,
        )


@dataclass(slots=True)
class PointerEvent:
    kind: PointerKind
    x_norm: float
    y_norm: float
    dx: float = 0.0
    dy: float = 0.0
    modifiers: int = 0

    def encode(self) -> bytes:
        return _POINTER_STRUCT.pack(
            int(self.kind),
            self.x_norm,
            self.y_norm,
            self.dx,
            self.dy,
            self.modifiers & 0xFFFF,
        )

    @staticmethod
    def decode(data: bytes) -> Optional["PointerEvent"]:
        if len(data) < 19:
            return None
        raw_kind, x_norm, y_norm, dx, dy, modifiers = _POINTER_STRUCT.unpack_from(data, 0)
        try:
            kind = PointerKind(raw_kind)
        except ValueError:
            return None
        return PointerEvent(
            kind=kind,
            x_norm=x_norm,
            y_norm=y_norm,
            dx=dx,
            dy=dy,
            modifiers=modifiers,
        )


@dataclass(slots=True)
class KeyEvent:
    keycode: int
    modifiers: int
    is_down: bool
    utf8_text: Optional[str] = None

    def encode(self) -> bytes:
        base = _KEY_BASE.pack(
            self.keycode & 0xFFFF,
            self.modifiers & 0xFFFF,
            1 if self.is_down else 0,
        )
        if self.utf8_text:
            return base + self.utf8_text.encode("utf-8")
        return base

    @staticmethod
    def decode(data: bytes) -> Optional["KeyEvent"]:
        if len(data) < 5:
            return None
        keycode, modifiers, raw_down = _KEY_BASE.unpack_from(data, 0)
        text: Optional[str] = None
        if len(data) > 5:
            try:
                text = data[5:].decode("utf-8")
            except UnicodeDecodeError:
                text = None
        return KeyEvent(
            keycode=keycode,
            modifiers=modifiers,
            is_down=(raw_down & 1) != 0,
            utf8_text=text,
        )


@dataclass(slots=True)
class StreamFeedback:
    rtt_ms: int
    loss_permille: int
    fps: int
    jitter_ms: int
    rx_kbps: int

    def encode(self) -> bytes:
        return _STREAM_FEEDBACK_STRUCT.pack(
            self.rtt_ms & 0xFFFF,
            self.loss_permille & 0xFFFF,
            self.fps & 0xFFFF,
            self.jitter_ms & 0xFFFF,
            self.rx_kbps & 0xFFFFFFFF,
        )

    @staticmethod
    def decode(data: bytes) -> Optional["StreamFeedback"]:
        if len(data) < 12:
            return None
        rtt_ms, loss_permille, fps, jitter_ms, rx_kbps = _STREAM_FEEDBACK_STRUCT.unpack_from(data, 0)
        return StreamFeedback(
            rtt_ms=rtt_ms,
            loss_permille=loss_permille,
            fps=fps,
            jitter_ms=jitter_ms,
            rx_kbps=rx_kbps,
        )


@dataclass(slots=True)
class MediaPacket:
    kind: MediaKind
    flags: MediaFlags
    layout_rev: int
    frame_seq: int
    slice_idx: int
    slice_count: int
    timestamp_us: int  # 48-bit unsigned big-endian
    payload: bytes

    def encode(self) -> bytes:
        ts = self.timestamp_us & 0xFFFFFFFFFFFF
        prefix = _MEDIA_HDR_PREFIX.pack(
            MAGIC,
            int(self.kind),
            int(self.flags) & 0xFF,
            self.layout_rev & 0xFFFFFFFF,
            self.frame_seq & 0xFFFFFFFF,
            self.slice_idx & 0xFFFF,
            self.slice_count & 0xFFFF,
        )
        ts_bytes = ts.to_bytes(6, "big")
        return prefix + ts_bytes + self.payload

    @staticmethod
    def decode(data: bytes) -> Optional["MediaPacket"]:
        if len(data) < MEDIA_HEADER_SIZE:
            return None
        magic, raw_kind, raw_flags, rev, seq, idx, count = _MEDIA_HDR_PREFIX.unpack_from(data, 0)
        if magic != MAGIC:
            return None
        try:
            kind = MediaKind(raw_kind)
        except ValueError:
            return None
        ts = int.from_bytes(data[18:24], "big")
        return MediaPacket(
            kind=kind,
            flags=MediaFlags(raw_flags),
            layout_rev=rev,
            frame_seq=seq,
            slice_idx=idx,
            slice_count=count,
            timestamp_us=ts,
            payload=data[MEDIA_HEADER_SIZE:],
        )


class KiriFec:
    """Backward-compatible single & striped multi-parity XOR FEC matching KiriProtocol.swift."""

    STRIPE_SIZE: int = 8
    STRIPE_THRESHOLD: int = 12

    @staticmethod
    def slice_frame(
        frame_data: bytes,
        flags: MediaFlags,
        layout_rev: int,
        frame_seq: int,
        timestamp_us: int,
        include_parity: bool = True,
        slice_payload: int = FOLD_VIDEO_SLICE_PAYLOAD,
    ) -> List[MediaPacket]:
        mtu = slice_payload
        frame_len = len(frame_data)
        if mtu < 1 or mtu > MAX_UDP_SLICE_PAYLOAD or frame_len > mtu * 0xFFFF:
            return []
        total = max(1, (frame_len + mtu - 1) // mtu)
        packets: List[MediaPacket] = []

        max_slice_len = min(mtu, frame_len)
        do_parity = include_parity and total >= 2

        if do_parity and total > KiriFec.STRIPE_THRESHOLD:
            stripes: List[tuple[int, int]] = []
            g_start = 0
            while g_start < total:
                rem = total - g_start
                if rem <= KiriFec.STRIPE_SIZE + 1:
                    stripes.append((g_start, rem))
                    break
                stripes.append((g_start, KiriFec.STRIPE_SIZE))
                g_start += KiriFec.STRIPE_SIZE

            if total + len(stripes) > 0xFFFF:
                return []

            for g, (group_start, group_count) in enumerate(stripes):
                stripe_parity_int = 0
                for i in range(group_start, group_start + group_count):
                    start = i * mtu
                    end = min(start + mtu, frame_len)
                    chunk = frame_data[start:end]
                    if len(chunk) < max_slice_len:
                        padded = chunk + b"\x00" * (max_slice_len - len(chunk))
                        stripe_parity_int ^= int.from_bytes(padded, "big")
                    else:
                        stripe_parity_int ^= int.from_bytes(chunk, "big")
                    packets.append(
                        MediaPacket(
                            kind=MediaKind.VIDEO_SLICE,
                            flags=flags,
                            layout_rev=layout_rev,
                            frame_seq=frame_seq,
                            slice_idx=i,
                            slice_count=total,
                            timestamp_us=timestamp_us,
                            payload=chunk,
                        )
                    )
                parity_bytes = stripe_parity_int.to_bytes(max_slice_len, "big")
                parity_payload = (
                    _STRIPE_FEC_HDR.pack(frame_len, group_start, group_count) + parity_bytes
                )
                packets.append(
                    MediaPacket(
                        kind=MediaKind.VIDEO_FEC_PARITY,
                        flags=flags,
                        layout_rev=layout_rev,
                        frame_seq=frame_seq,
                        slice_idx=total + 1 + g,
                        slice_count=total,
                        timestamp_us=timestamp_us,
                        payload=parity_payload,
                    )
                )
            return packets

        parity_int = 0
        for i in range(total):
            start = i * mtu
            end = min(start + mtu, frame_len)
            chunk = frame_data[start:end]
            if do_parity:
                if len(chunk) < max_slice_len:
                    padded = chunk + b"\x00" * (max_slice_len - len(chunk))
                    parity_int ^= int.from_bytes(padded, "big")
                else:
                    parity_int ^= int.from_bytes(chunk, "big")
            packets.append(
                MediaPacket(
                    kind=MediaKind.VIDEO_SLICE,
                    flags=flags,
                    layout_rev=layout_rev,
                    frame_seq=frame_seq,
                    slice_idx=i,
                    slice_count=total,
                    timestamp_us=timestamp_us,
                    payload=chunk,
                )
            )

        if do_parity:
            parity_bytes = parity_int.to_bytes(max_slice_len, "big")
            parity_payload = _U32_BE.pack(frame_len) + parity_bytes
            packets.append(
                MediaPacket(
                    kind=MediaKind.VIDEO_FEC_PARITY,
                    flags=flags,
                    layout_rev=layout_rev,
                    frame_seq=frame_seq,
                    slice_idx=total,
                    slice_count=total,
                    timestamp_us=timestamp_us,
                    payload=parity_payload,
                )
            )
        return packets

    @staticmethod
    def reassemble_striped(
        slices: Dict[int, bytes],
        parities: List[bytes],
        slice_count: int,
    ) -> Optional[bytes]:
        if slice_count < 1 or slice_count > 0xFFFF:
            return None
        working = dict(slices)
        if len(working) < slice_count:
            for parity in parities:
                if len(parity) < 8:
                    continue
                orig_len, group_start, group_count = _STRIPE_FEC_HDR.unpack_from(parity, 0)
                stride = len(parity) - 8
                tail = orig_len - (slice_count - 1) * stride
                if (
                    stride <= 0
                    or stride > MAX_UDP_SLICE_PAYLOAD
                    or tail <= 0
                    or tail > stride
                    or group_count < 2
                    or group_start + group_count > slice_count
                ):
                    continue
                missing = [i for i in range(group_start, group_start + group_count) if i not in working]
                if len(missing) != 1:
                    continue
                missing_idx = missing[0]
                recovered = int.from_bytes(parity[8:], "big")
                for i in range(group_start, group_start + group_count):
                    if i == missing_idx:
                        continue
                    chunk = working[i]
                    if len(chunk) < stride:
                        chunk = chunk + b"\x00" * (stride - len(chunk))
                    elif len(chunk) > stride:
                        chunk = chunk[:stride]
                    recovered ^= int.from_bytes(chunk, "big")
                recovered_bytes = recovered.to_bytes(stride, "big")
                expected_len = tail if missing_idx == slice_count - 1 else stride
                working[missing_idx] = recovered_bytes[:expected_len]

        if len(working) != slice_count:
            return None
        parts: List[bytes] = []
        for i in range(slice_count):
            chunk = working.get(i)
            if chunk is None:
                return None
            parts.append(chunk)
        return b"".join(parts)

    @staticmethod
    def reassemble(
        slices: Dict[int, bytes],
        parity: Optional[bytes],
        slice_count: int,
    ) -> Optional[bytes]:
        if slice_count < 1 or slice_count > 0xFFFF:
            return None
        if len(slices) == slice_count:
            parts: List[bytes] = []
            for i in range(slice_count):
                chunk = slices.get(i)
                if chunk is None:
                    return None
                parts.append(chunk)
            return b"".join(parts)

        if len(slices) != slice_count - 1 or parity is None or len(parity) < 4:
            return None
        (orig_len,) = _U32_BE.unpack_from(parity, 0)
        stride = len(parity) - 4
        tail = orig_len - (slice_count - 1) * stride
        if stride <= 0 or stride > MAX_UDP_SLICE_PAYLOAD or tail <= 0 or tail > stride:
            return None

        missing_idx = -1
        for i in range(slice_count):
            if i not in slices:
                missing_idx = i
                break
        if missing_idx < 0:
            return None

        recovered = int.from_bytes(parity[4:], "big")
        for idx, chunk in slices.items():
            if idx == missing_idx:
                continue
            if len(chunk) < stride:
                chunk = chunk + b"\x00" * (stride - len(chunk))
            elif len(chunk) > stride:
                chunk = chunk[:stride]
            recovered ^= int.from_bytes(chunk, "big")

        recovered_bytes = recovered.to_bytes(stride, "big")
        expected_len = tail if missing_idx == slice_count - 1 else stride

        out = bytearray()
        for i in range(slice_count):
            if i == missing_idx:
                out.extend(recovered_bytes[:expected_len])
            else:
                out.extend(slices[i])
        return bytes(out)


def pair_ack_payload(name: str = "Citadel") -> bytes:
    """Returns the canonical PAIR_ACK UTF-8 JSON payload for the Linux host."""
    doc = {
        "os": "linux",
        "name": name,
        "caps": ["mirror", "clipboard", "windows", "voice_voxtype", "launcher"],
    }
    return json.dumps(doc, separators=(",", ":")).encode("utf-8")


def capped_utf8(data: bytes, max_bytes: int = MAX_CLIPBOARD_BYTES) -> bytes:
    """Truncates UTF-8 bytes cleanly at a codepoint boundary."""
    if len(data) <= max_bytes:
        return data
    end = max_bytes
    while end > 0 and (data[end] & 0xC0) == 0x80:
        end -= 1
    return data[:end]
