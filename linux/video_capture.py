"""Hardware-accelerated HEVC Annex-B capture using gpu-screen-recorder.

Reads raw Annex-B HEVC NALUs from gpu-screen-recorder's stdout pipe, groups them
into complete Access Units (AUs), caches VPS/SPS/PPS and the latest keyframe AU
for instant REQUEST_IDR response on static desktops, and invokes on_access_unit.
"""

from __future__ import annotations

import asyncio
import logging
import os
import signal
import time
from dataclasses import dataclass
from typing import Awaitable, Callable, List, Optional

log = logging.getLogger("folio.capture")

# HEVC NAL unit types
NAL_VPS = 32
NAL_SPS = 33
NAL_PPS = 34
NAL_AUD = 35
NAL_PREFIX_SEI = 39
NAL_IDR_W_RADL = 19
NAL_IDR_N_LP = 20
NAL_CRA_NUT = 21

_IDR_TYPES = frozenset((NAL_IDR_W_RADL, NAL_IDR_N_LP, NAL_CRA_NUT))
_PREFIX_TYPES = frozenset((NAL_VPS, NAL_SPS, NAL_PPS, NAL_AUD, NAL_PREFIX_SEI))
_START_CODE_4 = b"\x00\x00\x00\x01"


@dataclass(slots=True)
class EncodedAccessUnit:
    annex_b: bytes
    is_keyframe: bool
    is_hevc: bool
    layout_rev: int
    generation: int
    frame_seq: int
    timestamp_us: int


def hevc_nal_type(nal_without_sc: bytes) -> int:
    if not nal_without_sc:
        return -1
    return (nal_without_sc[0] >> 1) & 0x3F


def is_vcl_nal(nal_type: int) -> bool:
    return 0 <= nal_type <= 31


def is_first_slice_in_pic(nal_without_sc: bytes) -> bool:
    # HEVC NAL header is 2 bytes; first_slice_segment_in_pic_flag is MSB of byte 2.
    return len(nal_without_sc) >= 3 and (nal_without_sc[2] & 0x80) != 0


class HevcAnnexBParser:
    """Streaming Annex-B HEVC Access Unit assembler."""

    def __init__(self) -> None:
        self._buf = bytearray()
        self._au_nals: List[bytes] = []
        self._au_has_vcl = False
        self._au_is_keyframe = False
        self.last_vps: Optional[bytes] = None
        self.last_sps: Optional[bytes] = None
        self.last_pps: Optional[bytes] = None
        self.last_keyframe_au: Optional[bytes] = None
        self.last_keyframe_time: float = 0.0
        self._frames_since_keyframe: int = 0

    def feed(self, chunk: bytes) -> List[tuple[bytes, bool]]:
        """Feeds raw Annex-B bytes and returns completed (annex_b_au, is_keyframe) tuples."""
        if not chunk:
            return []
        self._buf.extend(chunk)
        completed: List[tuple[bytes, bool]] = []

        # Find all start codes (00 00 00 01 or 00 00 01) in self._buf
        offsets: List[tuple[int, int]] = []  # (start_pos, sc_len)
        data = self._buf
        n = len(data)
        pos = 0
        while pos < n - 2:
            idx = data.find(b"\x00\x00", pos)
            if idx == -1 or idx >= n - 2:
                break
            if idx + 3 < n and data[idx + 2] == 0 and data[idx + 3] == 1:
                offsets.append((idx, 4))
                pos = idx + 4
            elif data[idx + 2] == 1:
                offsets.append((idx, 3))
                pos = idx + 3
            else:
                pos = idx + 1

        if len(offsets) < 2:
            # Keep buffer bounded if garbage ever arrives
            if len(self._buf) > 4 * 1024 * 1024:
                del self._buf[:-4]
            return completed

        # Every NAL between offsets[i] and offsets[i+1] is complete
        for i in range(len(offsets) - 1):
            start_i, sc_len_i = offsets[i]
            next_start, _ = offsets[i + 1]
            nal = bytes(data[start_i + sc_len_i : next_start])
            if nal:
                au = self._push_nal(nal)
                if au is not None:
                    completed.append(au)

        # Keep from the last start code onward (potentially incomplete NAL)
        last_pos, _ = offsets[-1]
        if last_pos > 0:
            del self._buf[:last_pos]
        return completed

    def _push_nal(self, nal: bytes) -> Optional[tuple[bytes, bool]]:
        ntype = hevc_nal_type(nal)
        emitted: Optional[tuple[bytes, bool]] = None

        if ntype == NAL_VPS:
            self.last_vps = nal
        elif ntype == NAL_SPS:
            self.last_sps = nal
        elif ntype == NAL_PPS:
            self.last_pps = nal

        # Detect Access Unit boundary
        starts_new_au = False
        if self._au_has_vcl:
            if ntype in _PREFIX_TYPES:
                starts_new_au = True
            elif is_vcl_nal(ntype) and is_first_slice_in_pic(nal):
                starts_new_au = True

        if starts_new_au:
            emitted = self._finalize_au()

        self._au_nals.append(nal)
        if is_vcl_nal(ntype):
            self._au_has_vcl = True
            if ntype in _IDR_TYPES:
                self._au_is_keyframe = True

        return emitted

    def _finalize_au(self) -> Optional[tuple[bytes, bool]]:
        if not self._au_nals or not self._au_has_vcl:
            self._au_nals.clear()
            self._au_has_vcl = False
            self._au_is_keyframe = False
            return None

        nals = self._au_nals
        is_kf = self._au_is_keyframe
        self._au_nals = []
        self._au_has_vcl = False
        self._au_is_keyframe = False

        if is_kf:
            types_present = {hevc_nal_type(x) for x in nals}
            prefix: List[bytes] = []
            if NAL_VPS not in types_present and self.last_vps is not None:
                prefix.append(self.last_vps)
            if NAL_SPS not in types_present and self.last_sps is not None:
                prefix.append(self.last_sps)
            if NAL_PPS not in types_present and self.last_pps is not None:
                prefix.append(self.last_pps)
            if prefix:
                nals = prefix + nals

        out = bytearray()
        for nal in nals:
            out.extend(_START_CODE_4)
            out.extend(nal)
        annex_b = bytes(out)

        if is_kf:
            self.last_keyframe_au = annex_b
            self.last_keyframe_time = time.monotonic()
            self._frames_since_keyframe = 0
        else:
            self._frames_since_keyframe += 1

        return (annex_b, is_kf)


class VideoCapturePipeline:
    """Manages gpu-screen-recorder subprocess and emits EncodedAccessUnits."""

    def __init__(
        self,
        on_access_unit: Callable[[EncodedAccessUnit], Awaitable[None]],
        on_capture_stopped: Optional[Callable[[int, int, Optional[int]], Awaitable[None]]] = None,
    ) -> None:
        self._on_access_unit = on_access_unit
        self._on_capture_stopped = on_capture_stopped
        self._lifecycle_lock = asyncio.Lock()
        self._proc: Optional[asyncio.subprocess.Process] = None
        self._reader_task: Optional[asyncio.Task[None]] = None
        self._stderr_task: Optional[asyncio.Task[None]] = None
        self._parser = HevcAnnexBParser()
        self._layout_rev: int = 0
        self._generation: int = 0
        self._frame_seq: int = 0
        self._monitor: str = "eDP-1"
        self._width: int = 1920
        self._height: int = 1200
        self._fps: int = 60
        self._bitrate_kbps: int = 12000
        self._running: bool = False

    @property
    def running(self) -> bool:
        return self._running

    async def start(
        self,
        monitor: str,
        width: int,
        height: int,
        fps: int,
        layout_rev: int,
        generation: int,
        bitrate_kbps: int = 12000,
    ) -> None:
        async with self._lifecycle_lock:
            await self._stop_locked()
            self._monitor = monitor
            self._width = max(2, (width // 2) * 2)
            self._height = max(2, (height // 2) * 2)
            self._fps = max(30, min(120, fps))
            self._layout_rev = layout_rev
            self._generation = generation
            self._bitrate_kbps = bitrate_kbps
            self._parser = HevcAnnexBParser()

            cmd = [
                "gpu-screen-recorder",
                "-w", self._monitor,
                "-s", f"{self._width}x{self._height}",
                "-f", str(self._fps),
                "-k", "hevc",
                "-c", "hevc",
                "-bm", "cbr",
                "-q", str(self._bitrate_kbps),
                "-keyint", "1",
                "-fm", "cfr",
                "-tune", "performance",
                "-cursor", "yes",
            ]
            log.info(
                "Starting capture rev=%d gen=%d cmd=%s",
                layout_rev, generation, " ".join(cmd),
            )
            self._proc = await asyncio.create_subprocess_exec(
                *cmd,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
                start_new_session=True,
            )
            self._running = True
            self._reader_task = asyncio.create_task(self._read_loop(self._proc, generation, layout_rev))
            self._stderr_task = asyncio.create_task(self._stderr_loop(self._proc))

    async def stop(self) -> None:
        async with self._lifecycle_lock:
            await self._stop_locked()

    async def _stop_locked(self) -> None:
        self._running = False
        proc = self._proc
        self._proc = None
        if proc is not None and proc.returncode is None:
            try:
                os.killpg(proc.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
            except OSError:
                try:
                    proc.terminate()
                except ProcessLookupError:
                    pass
            try:
                await asyncio.wait_for(proc.wait(), timeout=1.5)
            except (ProcessLookupError, asyncio.TimeoutError):
                try:
                    os.killpg(proc.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                except OSError:
                    try:
                        proc.kill()
                    except ProcessLookupError:
                        pass
                try:
                    await asyncio.wait_for(proc.wait(), timeout=1.0)
                except (ProcessLookupError, asyncio.TimeoutError):
                    pass
        for task in (self._reader_task, self._stderr_task):
            if task is not None and not task.done():
                task.cancel()
                try:
                    await task
                except asyncio.CancelledError:
                    pass
        self._reader_task = None
        self._stderr_task = None

    async def request_immediate_keyframe(self) -> bool:
        """Emits cached VPS/SPS/PPS+IDR only on a true static desktop / initial prime.

        Replaying a stale IDR after P-frames have already been encoded would corrupt
        the decoder DPB and flash the display backwards; in that case we return False
        and let the next live hardware IDR (<=1s with -keyint 1) satisfy the request.
        """
        cached = self._parser.last_keyframe_au
        if cached is None or not self._running or self._parser._frames_since_keyframe != 0:
            return False
        self._frame_seq = (self._frame_seq + 1) & 0xFFFFFFFF
        unit = EncodedAccessUnit(
            annex_b=cached,
            is_keyframe=True,
            is_hevc=True,
            layout_rev=self._layout_rev,
            generation=self._generation,
            frame_seq=self._frame_seq,
            timestamp_us=int(time.monotonic_ns() // 1_000),
        )
        await self._on_access_unit(unit)
        return True

    async def _read_loop(
        self,
        proc: asyncio.subprocess.Process,
        generation: int,
        layout_rev: int,
    ) -> None:
        assert proc.stdout is not None
        cancelled = False
        try:
            while self._running and self._generation == generation:
                chunk = await proc.stdout.read(65536)
                if not chunk:
                    break
                units = self._parser.feed(chunk)
                for annex_b, is_kf in units:
                    if not self._running or self._generation != generation:
                        return
                    self._frame_seq = (self._frame_seq + 1) & 0xFFFFFFFF
                    unit = EncodedAccessUnit(
                        annex_b=annex_b,
                        is_keyframe=is_kf,
                        is_hevc=True,
                        layout_rev=layout_rev,
                        generation=generation,
                        frame_seq=self._frame_seq,
                        timestamp_us=int(time.monotonic_ns() // 1_000),
                    )
                    await self._on_access_unit(unit)
        except asyncio.CancelledError:
            cancelled = True
            raise
        except Exception as exc:
            log.error("Capture read loop error: %s", exc)
        finally:
            if proc.returncode is None:
                try:
                    await proc.wait()
                except Exception:
                    pass
            unexpected = (
                not cancelled
                and self._running
                and self._generation == generation
                and self._proc is proc
            )
            if self._generation == generation:
                self._running = False
            if self._proc is proc:
                self._proc = None
            if unexpected and self._on_capture_stopped is not None:
                asyncio.create_task(
                    self._on_capture_stopped(generation, layout_rev, proc.returncode)
                )

    @staticmethod
    async def _stderr_loop(proc: asyncio.subprocess.Process) -> None:
        assert proc.stderr is not None
        try:
            while True:
                line = await proc.stderr.readline()
                if not line:
                    break
                text = line.decode("utf-8", errors="replace").strip()
                if text and ("error" in text.lower() or "warn" in text.lower() or "connected" in text.lower()):
                    log.info("[gsr] %s", text)
        except asyncio.CancelledError:
            raise
        except Exception:
            pass
