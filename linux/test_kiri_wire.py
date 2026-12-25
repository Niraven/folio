"""Unit tests for Folio Linux Host KiriWire protocol, FEC, keymap, and HEVC AU parser."""

from __future__ import annotations

import asyncio
import json
import struct
import unittest
from typing import List, Tuple
from unittest.mock import patch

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
    StreamFeedback,
    capped_utf8,
    pair_ack_payload,
)
from uinput_injector import (
    ABS_X,
    ABS_Y,
    BTN_LEFT,
    EV_ABS,
    EV_KEY,
    EV_REL,
    EV_SYN,
    REL_X,
    REL_Y,
    UInputInjector,
)
from video_capture import EncodedAccessUnit, HevcAnnexBParser, VideoCapturePipeline
from hypr_windows import WORKSPACE_SWITCH_FLAG, HyprWindowController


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

    def test_stream_feedback_12byte_be_roundtrip(self) -> None:
        self.assertEqual(int(ControlType.STREAM_FEEDBACK), 0x51)
        fb = StreamFeedback(rtt_ms=14, loss_permille=25, fps=120, jitter_ms=3, rx_kbps=18_500)
        raw = fb.encode()
        self.assertEqual(len(raw), 12)
        self.assertEqual(struct.unpack("!HHHHI", raw), (14, 25, 120, 3, 18_500))
        self.assertEqual(StreamFeedback.decode(raw), fb)
        self.assertIsNone(StreamFeedback.decode(raw[:11]))

        frame = ControlFrame(type=ControlType.STREAM_FEEDBACK, layout_rev=2, seq=9, payload=raw)
        buf = bytearray(frame.encode())
        decoded_frame = ControlFrame.decode_from_buffer(buf)
        self.assertEqual(decoded_frame, frame)

    def test_striped_xor_fec_40_slices_interleaved_and_multi_recovery(self) -> None:
        # 39 full slices + 1 partial slice = 40 slices -> 5 stripes of 8
        frame = bytes((i * 53 + 7) & 0xFF for i in range(FOLD_VIDEO_SLICE_PAYLOAD * 39 + 511))
        packets = KiriFec.slice_frame(
            frame_data=frame,
            flags=MediaFlags.HEVC | MediaFlags.KEYFRAME,
            layout_rev=4,
            frame_seq=77,
            timestamp_us=987654321,
            include_parity=True,
            slice_payload=FOLD_VIDEO_SLICE_PAYLOAD,
        )
        # 40 data slices + 5 striped parity packets = 45 packets
        self.assertEqual(len(packets), 45)

        # Verify interleaving: 8 data slices followed immediately by 1 parity packet per stripe
        parity_pkts: List[MediaPacket] = []
        data_pkts: List[MediaPacket] = []
        for g in range(5):
            block = packets[g * 9 : (g + 1) * 9]
            for j in range(8):
                self.assertEqual(block[j].kind, MediaKind.VIDEO_SLICE)
                self.assertEqual(block[j].slice_idx, g * 8 + j)
                self.assertEqual(block[j].slice_count, 40)
                data_pkts.append(block[j])
            par = block[8]
            self.assertEqual(par.kind, MediaKind.VIDEO_FEC_PARITY)
            self.assertEqual(par.slice_idx, 40 + 1 + g)
            self.assertGreater(par.slice_idx, par.slice_count)
            self.assertEqual(par.slice_count, 40)
            self.assertEqual(len(par.payload), 8 + FOLD_VIDEO_SLICE_PAYLOAD)
            orig_len, group_start, group_count = struct.unpack_from("!IHH", par.payload, 0)
            self.assertEqual(orig_len, len(frame))
            self.assertEqual(group_start, g * 8)
            self.assertEqual(group_count, 8)
            parity_pkts.append(par)

        # Drop 1 slice in EVERY stripe simultaneously (including the short last slice #39)
        dropped = {0, 11, 19, 28, 39}
        received = {p.slice_idx: p.payload for p in data_pkts if p.slice_idx not in dropped}
        recovered = KiriFec.reassemble_striped(
            received,
            [p.payload for p in parity_pkts],
            slice_count=40,
        )
        self.assertEqual(recovered, frame)

        # 17 slices: trailing 1-slice remainder merges into previous stripe -> groups (0,8) and (8,9)
        frame17 = bytes((i * 29 + 3) & 0xFF for i in range(FOLD_VIDEO_SLICE_PAYLOAD * 16 + 100))
        pkts17 = KiriFec.slice_frame(
            frame_data=frame17,
            flags=MediaFlags.HEVC | MediaFlags.KEYFRAME,
            layout_rev=1,
            frame_seq=17,
            timestamp_us=1700,
            include_parity=True,
            slice_payload=FOLD_VIDEO_SLICE_PAYLOAD,
        )
        self.assertEqual(len(pkts17), 19)  # 17 data + 2 parity
        par17 = [p for p in pkts17 if p.kind == MediaKind.VIDEO_FEC_PARITY]
        self.assertEqual(len(par17), 2)
        self.assertEqual(struct.unpack_from("!IHH", par17[0].payload, 0), (len(frame17), 0, 8))
        self.assertEqual(struct.unpack_from("!IHH", par17[1].payload, 0), (len(frame17), 8, 9))
        received17 = {p.slice_idx: p.payload for p in pkts17 if p.kind == MediaKind.VIDEO_SLICE and p.slice_idx not in (3, 16)}
        self.assertEqual(
            KiriFec.reassemble_striped(received17, [p.payload for p in par17], slice_count=17),
            frame17,
        )

    def test_small_frame_12_slices_uses_legacy_single_parity(self) -> None:
        frame12 = bytes((i * 19 + 5) & 0xFF for i in range(FOLD_VIDEO_SLICE_PAYLOAD * 11 + 200))
        pkts = KiriFec.slice_frame(
            frame_data=frame12,
            flags=MediaFlags.HEVC,
            layout_rev=1,
            frame_seq=12,
            timestamp_us=1200,
            include_parity=True,
            slice_payload=FOLD_VIDEO_SLICE_PAYLOAD,
        )
        self.assertEqual(len(pkts), 13)  # 12 data + 1 legacy parity
        par = pkts[-1]
        self.assertEqual(par.kind, MediaKind.VIDEO_FEC_PARITY)
        self.assertEqual(par.slice_idx, 12)
        self.assertEqual(par.slice_count, 12)
        self.assertEqual(len(par.payload), 4 + FOLD_VIDEO_SLICE_PAYLOAD)
        received = {p.slice_idx: p.payload for p in pkts[:12] if p.slice_idx != 11}
        self.assertEqual(KiriFec.reassemble(received, par.payload, slice_count=12), frame12)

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

    def test_monotonic_frame_seq_across_pipeline_restarts(self) -> None:
        sc = b"\x00\x00\x00\x01"
        vps = bytes([(32 << 1), 0x01, 0xAA])
        sps = bytes([(33 << 1), 0x01, 0xBB])
        pps = bytes([(34 << 1), 0x01, 0xCC])
        idr = bytes([(19 << 1), 0x01, 0x80, 0x11, 0x22])
        p1 = bytes([(1 << 1), 0x01, 0x80, 0x33])
        p2 = bytes([(1 << 1), 0x01, 0x80, 0x44])
        p3 = bytes([(1 << 1), 0x01, 0x80, 0x55])
        stream = sc + vps + sc + sps + sc + pps + sc + idr + sc + p1 + sc + p2 + sc + p3

        class _FakeStream:
            def __init__(self, payload: bytes) -> None:
                self._chunks = [payload, b""]

            async def read(self, _n: int = -1) -> bytes:
                return self._chunks.pop(0) if self._chunks else b""

            async def readline(self) -> bytes:
                return b""

        class _FakeProc:
            def __init__(self, payload: bytes) -> None:
                self.pid = 999999
                self.returncode: int | None = None
                self.stdout = _FakeStream(payload)
                self.stderr = _FakeStream(b"")

            async def wait(self) -> int:
                self.returncode = 0
                return 0

            def terminate(self) -> None:
                self.returncode = 0

            def kill(self) -> None:
                self.returncode = -9

        emitted: List[EncodedAccessUnit] = []

        async def _run() -> None:
            async def on_au(unit: EncodedAccessUnit) -> None:
                emitted.append(unit)

            pipeline = VideoCapturePipeline(on_access_unit=on_au)

            async def fake_exec(*_args: object, **_kwargs: object) -> _FakeProc:
                return _FakeProc(stream)

            with patch("asyncio.create_subprocess_exec", side_effect=fake_exec):
                await pipeline.start("eDP-1", 1920, 1200, 60, layout_rev=1, generation=1)
                await asyncio.sleep(0.05)
                await pipeline.start("eDP-1", 1280, 800, 60, layout_rev=2, generation=2)
                await asyncio.sleep(0.05)
                await pipeline.stop()

        asyncio.run(_run())
        self.assertGreaterEqual(len(emitted), 4)
        seqs = [u.frame_seq for u in emitted]
        self.assertEqual(seqs, list(range(1, len(emitted) + 1)))
        revs = {u.layout_rev for u in emitted}
        self.assertEqual(revs, {1, 2})

    def test_synthetic_modifiers_released_on_keyup_zero_stuck(self) -> None:
        class _FakeDev:
            def __init__(self) -> None:
                self.events: List[Tuple[int, int, int]] = []

            def emit(self, ev_type: int, code: int, value: int) -> None:
                self.events.append((ev_type, code, value))

            def syn(self) -> None:
                self.events.append((EV_SYN, 0, 0))

            def close(self) -> None:
                pass

        with patch.object(UInputInjector, "_init_devices", lambda self: None):
            inj = UInputInjector()
        kbd = _FakeDev()
        inj._kbd_dev = kbd  # type: ignore[assignment]
        inj._ready = True

        # Press Cmd+C (keycode 8 = C, MOD_CTRL -> KEY_LEFTCTRL)
        inj.inject_key(8, MOD_CTRL, True)
        self.assertIn(KEY_LEFTCTRL, inj._held_keys)
        self.assertIn(KEY_C, inj._held_keys)
        self.assertEqual(inj._synth_mods_by_key.get(KEY_C), [KEY_LEFTCTRL])

        # Key repeat on C must not drop recorded synthetic modifier
        inj.inject_key(8, MOD_CTRL, True)
        self.assertEqual(inj._synth_mods_by_key.get(KEY_C), [KEY_LEFTCTRL])

        # Release C -> both C and synthesized KEY_LEFTCTRL must be released
        inj.inject_key(8, MOD_CTRL, False)
        self.assertEqual(inj._held_keys, set())
        self.assertEqual(inj._synth_mods_by_key, {})

        # Verify KEY_LEFTCTRL down (1) and up (0) were both emitted
        ctrl_events = [v for (t, c, v) in kbd.events if t == EV_KEY and c == KEY_LEFTCTRL]
        self.assertEqual(ctrl_events, [1, 0])

        # Also verify release_all clears active synthetic modifiers
        inj.inject_key(9, MOD_SHIFT, True)
        self.assertIn(KEY_LEFTSHIFT, inj._held_keys)
        inj.release_all()
        self.assertEqual(inj._held_keys, set())
        self.assertEqual(inj._synth_mods_by_key, {})

    def test_subpixel_trackpad_accumulation_and_same_device_abs_click(self) -> None:
        class _FakeDev:
            def __init__(self) -> None:
                self.events: List[Tuple[int, int, int]] = []

            def emit(self, ev_type: int, code: int, value: int) -> None:
                self.events.append((ev_type, code, value))

            def syn(self) -> None:
                self.events.append((EV_SYN, 0, 0))

            def close(self) -> None:
                pass

        with patch.object(UInputInjector, "_init_devices", lambda self: None):
            inj = UInputInjector()
        abs_dev = _FakeDev()
        rel_dev = _FakeDev()
        inj._abs_dev = abs_dev  # type: ignore[assignment]
        inj._rel_dev = rel_dev  # type: ignore[assignment]
        inj._ready = True

        # 10 slow trackpad deltas of +0.3px X and -0.25px Y -> should sum to +3 X and -2/-3 Y (not 0!)
        for _ in range(10):
            inj.inject_pointer(
                PointerEvent(
                    kind=PointerKind.MOVE_RELATIVE,
                    x_norm=-1.0,
                    y_norm=-1.0,
                    dx=0.3,
                    dy=-0.25,
                )
            )
        total_dx = sum(v for (t, c, v) in rel_dev.events if t == EV_REL and c == REL_X)
        total_dy = sum(v for (t, c, v) in rel_dev.events if t == EV_REL and c == REL_Y)
        self.assertEqual(total_dx, 3)
        self.assertIn(total_dy, (-2, -3))

        # Direct touch LEFT_DOWN + LEFT_UP with explicit coords must stay on _abs_dev
        rel_before = len(rel_dev.events)
        inj.inject_pointer(
            PointerEvent(
                kind=PointerKind.LEFT_DOWN,
                x_norm=0.5,
                y_norm=0.5,
                dx=0.0,
                dy=0.0,
            )
        )
        inj.inject_pointer(
            PointerEvent(
                kind=PointerKind.LEFT_UP,
                x_norm=0.5,
                y_norm=0.5,
                dx=0.0,
                dy=0.0,
            )
        )
        self.assertEqual(len(rel_dev.events), rel_before)
        abs_btn = [v for (t, c, v) in abs_dev.events if t == EV_KEY and c == BTN_LEFT]
        abs_axes = [c for (t, c, _) in abs_dev.events if t == EV_ABS]
        self.assertEqual(abs_btn, [1, 0])
        self.assertIn(ABS_X, abs_axes)
        self.assertIn(ABS_Y, abs_axes)
        self.assertEqual(inj._held_buttons, set())

    def test_hypr_address_to_u32_clears_bit_31(self) -> None:
        # Verify a wide sample of addresses (including ones whose raw CRC32 has bit 31 set)
        # always yield non-zero 31-bit IDs that never collide with WORKSPACE_SWITCH_FLAG.
        saw_high_crc = False
        import zlib

        for idx in range(128):
            addr = f"0x55a8f{idx:06x}"
            if (zlib.crc32(addr.encode("utf-8")) & WORKSPACE_SWITCH_FLAG) != 0:
                saw_high_crc = True
            wid = HyprWindowController._address_to_u32(addr)
            self.assertGreater(wid, 0)
            self.assertEqual(wid & WORKSPACE_SWITCH_FLAG, 0)
            self.assertLessEqual(wid, 0x7FFFFFFF)
        self.assertTrue(saw_high_crc)

    def test_hypr_workspace_switch_flag_and_live_workspaces(self) -> None:
        ctrl = HyprWindowController()

        # Encoding/decoding WORKSPACE_SWITCH_FLAG for workspace 4
        encoded_ws = WORKSPACE_SWITCH_FLAG | 4
        self.assertNotEqual(encoded_ws & WORKSPACE_SWITCH_FLAG, 0)
        self.assertEqual(encoded_ws & 0x7FFFFFFF, 4)

        class _FakeCompleted:
            def __init__(self, rc: int) -> None:
                self.returncode = rc

        with patch("hypr_windows.subprocess.run", return_value=_FakeCompleted(0)) as mock_run:
            self.assertTrue(ctrl.bring_window(encoded_ws))
            mock_run.assert_called_once()
            args = mock_run.call_args.args[0]
            self.assertEqual(args, ["hyprctl", "dispatch", "workspace", "4"])

        # Workspace ID 0 with flag set is rejected without shelling out
        with patch("hypr_windows.subprocess.run") as mock_run:
            self.assertFalse(ctrl.bring_window(WORKSPACE_SWITCH_FLAG))
            mock_run.assert_not_called()

        # Live workspaces + per-window workspace metadata in list_windows snapshot
        fake_clients = [
            {
                "address": "0x55a8f000001",
                "mapped": True,
                "hidden": False,
                "size": [1280, 720],
                "class": "ghostty",
                "title": "Citadel",
                "pid": 1234,
                "monitor": 0,
                "workspace": {"id": 2, "name": "2"},
            }
        ]
        fake_active = {"address": "0x55a8f000001", "class": "ghostty"}
        # Include negative/special workspace (-99) and >12 positive workspaces to test filtering & cap
        fake_workspaces = [
            {"id": -99, "name": "special:scratch", "windows": 1},
            *[{"id": i, "name": str(i), "windows": i % 3} for i in range(15, 0, -1)],
        ]
        fake_active_ws = {"id": 2, "name": "2"}

        def _fake_hyprctl(cmd: List[str], timeout: float = 1.5) -> object:
            mapping = {
                ("clients",): fake_clients,
                ("activewindow",): fake_active,
                ("workspaces",): fake_workspaces,
                ("activeworkspace",): fake_active_ws,
            }
            return mapping.get(tuple(cmd))

        with patch("hypr_windows._run_hyprctl_json", side_effect=_fake_hyprctl):
            snap = json.loads(ctrl.list_windows(target_monitor_id=0).decode("utf-8"))

        self.assertEqual(len(snap["windows"]), 1)
        win = snap["windows"][0]
        self.assertEqual(win["workspaceId"], 2)
        self.assertEqual(win["workspaceName"], "2")
        self.assertEqual(win["windowID"] & WORKSPACE_SWITCH_FLAG, 0)

        wss = snap["workspaces"]
        self.assertEqual(len(wss), 12)
        self.assertEqual([w["id"] for w in wss], list(range(1, 13)))
        self.assertTrue(wss[1]["active"])
        self.assertFalse(wss[0]["active"])
        self.assertEqual(wss[1]["windows"], 2)


if __name__ == "__main__":
    unittest.main()
