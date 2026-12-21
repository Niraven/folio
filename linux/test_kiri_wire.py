"""Unit tests for Folio Linux Host KiriWire protocol, FEC, keymap, and HEVC AU parser."""

from __future__ import annotations

import json
import struct
import unittest

from keymap import (
    KEY_0,
    KEY_9,
    KEY_A,
    KEY_BACKSPACE,
    KEY_C,
    KEY_DOWN,
    KEY_ENTER,
    KEY_ESC,
    KEY_LEFT,
    KEY_LEFTALT,
    KEY_LEFTCTRL,
    KEY_LEFTMETA,
    KEY_LEFTSHIFT,
    KEY_RIGHT,
    KEY_RIGHTALT,
    KEY_TAB,
    KEY_UP,
    KEY_V,
    KEY_Z,
    MOD_ALT_OPT,
    MOD_CMD_SUPER,
    MOD_CTRL,
    MOD_SHIFT,
    map_macos_keycode,
    modifier_mask_to_linux_keys,
)
from kiri_wire import (
    CONTROL_HEADER_SIZE,
    FOLD_VIDEO_SLICE_PAYLOAD,
    MAGIC,
    MEDIA_HEADER_SIZE,
    ControlFrame,
    ControlType,
    FoldPosture,
    KeyEvent,
    KiriFec,
    MediaFlags,
    MediaKind,
    MediaPacket,
    PointerEvent,
    PointerKind,
    ResizeRequest,
    capped_utf8,
    pair_ack_payload,
)
from video_capture import HevcAnnexBParser


class TestKiriWire(unittest.TestCase):
    def test_control_frame_exact_bytes_and_resync(self) -> None:
        payload = b"hello-citadel"
        frame = ControlFrame(
            type=ControlType.HEARTBEAT_PONG,
            flags=1,
            layout_rev=7,
            seq=42,
            payload=payload,
        )
        encoded = frame.encode()
        self.assertEqual(len(encoded), CONTROL_HEADER_SIZE + len(payload))
        magic, ctype, flags, rev, seq, plen = struct.unpack("!IBBIII", encoded[:18])
        self.assertEqual(magic, MAGIC)
        self.assertEqual(ctype, ControlType.HEARTBEAT_PONG)
        self.assertEqual(flags, 1)
        self.assertEqual(rev, 7)
        self.assertEqual(seq, 42)
        self.assertEqual(plen, len(payload))
        self.assertEqual(encoded[18:], payload)

        # Leading garbage resync + partial read safety
        buf = bytearray(b"\xde\xad\xbe" + encoded[:10])
        self.assertIsNone(ControlFrame.decode_from_buffer(buf))
        buf.extend(encoded[10:])
        decoded = ControlFrame.decode_from_buffer(buf)
        self.assertEqual(decoded, frame)
        self.assertEqual(len(buf), 0)

    def test_resize_and_pointer_and_key_roundtrip(self) -> None:
        req = ResizeRequest(
            width_px=1920,
            height_px=1200,
            scale_x100=150,
            fps=60,
            posture=FoldPosture.UNFOLDED,
            mirror=True,
        )
        raw_req = req.encode()
        self.assertEqual(len(raw_req), 9)
        self.assertEqual(ResizeRequest.decode(raw_req), req)
        # 8-byte legacy ResizeRequest without mirror flag
        legacy = ResizeRequest.decode(raw_req[:8])
        self.assertIsNotNone(legacy)
        assert legacy is not None
        self.assertFalse(legacy.mirror)

        ptr = PointerEvent(
            kind=PointerKind.SCROLL,
            x_norm=0.5,
            y_norm=0.25,
            dx=-2.5,
            dy=14.0,
            modifiers=MOD_CTRL,
        )
        raw_ptr = ptr.encode()
        self.assertEqual(len(raw_ptr), 19)
        dec_ptr = PointerEvent.decode(raw_ptr)
        self.assertIsNotNone(dec_ptr)
        assert dec_ptr is not None
        self.assertEqual(dec_ptr.kind, PointerKind.SCROLL)
        self.assertAlmostEqual(dec_ptr.x_norm, 0.5, places=5)
        self.assertAlmostEqual(dec_ptr.dy, 14.0, places=5)
        self.assertEqual(dec_ptr.modifiers, MOD_CTRL)

        kev = KeyEvent(keycode=8, modifiers=MOD_CTRL, is_down=True, utf8_text="c")
        self.assertEqual(KeyEvent.decode(kev.encode()), kev)

    def test_media_packet_24_byte_header_and_48bit_ts(self) -> None:
        ts = (1 << 44) + 0x123456789A
        pkt = MediaPacket(
            kind=MediaKind.VIDEO_SLICE,
            flags=MediaFlags.HEVC | MediaFlags.KEYFRAME,
            layout_rev=3,
            frame_seq=99,
            slice_idx=2,
            slice_count=5,
            timestamp_us=ts,
            payload=b"\x00\x00\x00\x01\x40\x01",
        )
        raw = pkt.encode()
        self.assertEqual(len(raw), MEDIA_HEADER_SIZE + len(pkt.payload))
        self.assertEqual(raw[:4], b"KIRI")
        decoded = MediaPacket.decode(raw)
        self.assertEqual(decoded, pkt)

    def test_kiri_fec_xor_parity_and_recovery(self) -> None:
        # 3 full slices + 1 partial slice (3*1152 + 317 = 3773 bytes)
        frame = bytes((i * 37 + 13) & 0xFF for i in range(FOLD_VIDEO_SLICE_PAYLOAD * 3 + 317))
        packets = KiriFec.slice_frame(
            frame_data=frame,
            flags=MediaFlags.HEVC | MediaFlags.KEYFRAME,
            layout_rev=2,
            frame_seq=11,
            timestamp_us=123456789,
            include_parity=True,
            slice_payload=FOLD_VIDEO_SLICE_PAYLOAD,
        )
        # 4 data slices + 1 parity slice
        self.assertEqual(len(packets), 5)
        data_pkts = packets[:4]
        parity_pkt = packets[4]
        self.assertEqual(parity_pkt.kind, MediaKind.VIDEO_FEC_PARITY)
        self.assertEqual(parity_pkt.slice_idx, 4)
        self.assertEqual(parity_pkt.slice_count, 4)
        self.assertEqual(len(parity_pkt.payload), 4 + FOLD_VIDEO_SLICE_PAYLOAD)
        (encoded_len,) = struct.unpack_from("!I", parity_pkt.payload, 0)
        self.assertEqual(encoded_len, len(frame))

        # Recover every possible single dropped slice (first, middle, last short slice)
        for drop_idx in range(4):
            received = {p.slice_idx: p.payload for p in data_pkts if p.slice_idx != drop_idx}
            recovered = KiriFec.reassemble(received, parity_pkt.payload, slice_count=4)
            self.assertEqual(recovered, frame, f"Failed to recover dropped slice {drop_idx}")

        # Single-slice frame does not emit redundant parity packet
        tiny = b"small-frame"
        tiny_pkts = KiriFec.slice_frame(
            frame_data=tiny,
            flags=MediaFlags.HEVC,
            layout_rev=1,
            frame_seq=1,
            timestamp_us=1,
            include_parity=True,
        )
        self.assertEqual(len(tiny_pkts), 1)
        self.assertEqual(tiny_pkts[0].kind, MediaKind.VIDEO_SLICE)

    def test_pair_ack_json(self) -> None:
        raw = pair_ack_payload("Citadel")
        parsed = json.loads(raw.decode("utf-8"))
        self.assertEqual(
            parsed,
            {
                "os": "linux",
                "name": "Citadel",
                "caps": ["mirror", "clipboard", "windows", "voice_voxtype", "launcher"],
            },
        )

    def test_keymap_essential_bindings(self) -> None:
        # Super / Launcher & Right Alt / Voxtype
        self.assertEqual(map_macos_keycode(55), KEY_LEFTMETA)
        self.assertEqual(map_macos_keycode(61), KEY_RIGHTALT)
        # Essential editing & nav
        self.assertEqual(map_macos_keycode(8), KEY_C)
        self.assertEqual(map_macos_keycode(9), KEY_V)
        self.assertEqual(map_macos_keycode(53), KEY_ESC)
        self.assertEqual(map_macos_keycode(48), KEY_TAB)
        self.assertEqual(map_macos_keycode(36), KEY_ENTER)
        self.assertEqual(map_macos_keycode(51), KEY_BACKSPACE)
        self.assertEqual(map_macos_keycode(123), KEY_LEFT)
        self.assertEqual(map_macos_keycode(124), KEY_RIGHT)
        self.assertEqual(map_macos_keycode(125), KEY_DOWN)
        self.assertEqual(map_macos_keycode(126), KEY_UP)
        # A-Z & 0-9 boundaries
        self.assertEqual(map_macos_keycode(0), KEY_A)
        self.assertEqual(map_macos_keycode(6), KEY_Z)
        self.assertEqual(map_macos_keycode(29), KEY_0)
        self.assertEqual(map_macos_keycode(25), KEY_9)
        # Modifiers bitmask
        self.assertEqual(
            modifier_mask_to_linux_keys(MOD_CTRL | MOD_SHIFT | MOD_ALT_OPT | MOD_CMD_SUPER),
            [KEY_LEFTCTRL, KEY_LEFTSHIFT, KEY_LEFTALT, KEY_LEFTMETA],
        )

    def test_hevc_annexb_parser_groups_vps_sps_pps_idr(self) -> None:
        sc = b"\x00\x00\x00\x01"
        vps = bytes([(32 << 1), 0x01, 0xAA])
        sps = bytes([(33 << 1), 0x01, 0xBB])
        pps = bytes([(34 << 1), 0x01, 0xCC])
        idr = bytes([(19 << 1), 0x01, 0x80, 0x11, 0x22])  # first_slice_in_pic = 1
        p1 = bytes([(1 << 1), 0x01, 0x80, 0x33])
        p2 = bytes([(1 << 1), 0x01, 0x80, 0x44])
        p3 = bytes([(1 << 1), 0x01, 0x80, 0x55])

        stream = sc + vps + sc + sps + sc + pps + sc + idr + sc + p1 + sc + p2 + sc + p3
        parser = HevcAnnexBParser()
        aus = parser.feed(stream)
        # AU1 (VPS+SPS+PPS+IDR) is finalized when P1 arrives; AU2 (P1) when P2 arrives (P3 terminates P2)
        self.assertEqual(len(aus), 2)
        au0_bytes, au0_kf = aus[0]
        au1_bytes, au1_kf = aus[1]
        self.assertTrue(au0_kf)
        self.assertEqual(au0_bytes, sc + vps + sc + sps + sc + pps + sc + idr)
        self.assertEqual(parser.last_keyframe_au, au0_bytes)
        self.assertFalse(au1_kf)
        self.assertEqual(au1_bytes, sc + p1)

    def test_capped_utf8_preserves_multibyte_boundary(self) -> None:
        # '€' is 3 bytes in UTF-8
        data = ("€" * 5).encode("utf-8")
        self.assertEqual(len(data), 15)
        cut = capped_utf8(data, max_bytes=10)
        self.assertEqual(cut.decode("utf-8"), "€€€")
        self.assertEqual(len(cut), 9)


if __name__ == "__main__":
    unittest.main()
