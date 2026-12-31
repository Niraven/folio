#!/usr/bin/env python3
"""Folio Linux Host — KiriWire v1 server for Citadel (Arch Linux / Hyprland).

Listens on:
  - TCP 7710 (control channel, TCP_NODELAY)
  - UDP 7713 (HEVC Annex-B + XOR FEC media channel, 12 pkts/ms burst pacing)

Strictly restricted to the paired Tailscale IPv4 phone address.
"""

from __future__ import annotations

import asyncio
import ipaddress
import logging
import os
import signal
import socket
import struct
import subprocess
import threading
import time
from pathlib import Path
from typing import Optional, Tuple

from hypr_windows import DesktopLayout, HyprWindowController, query_desktop_layout
from kiri_wire import (
    CONTROL_PORT,
    FOLD_VIDEO_SLICE_PAYLOAD,
    MEDIA_PORT,
    ControlFrame,
    ControlType,
    KeyEvent,
    KiriFec,
    MediaFlags,
    PointerEvent,
    ResizeRequest,
    StreamFeedback,
    capped_utf8,
    pair_ack_payload,
)
from uinput_injector import UInputInjector
from video_capture import EncodedAccessUnit, VideoCapturePipeline

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
)
log = logging.getLogger("folio.host")

DEFAULT_PAIRED_PHONE = ""
PAIRED_PHONE_PATH = Path.home() / ".config" / "folio" / "paired_phone"
MAX_CONTROL_BUFFER_BYTES = 1_048_576
UDP_BURST_SIZE_LAN_MAX = 8
UDP_BURST_SIZE_LAN = 6
UDP_BURST_SIZE_WAN = 3
UDP_BURST_INTERVAL_SEC = 0.001  # up to 8 pkts/ms clean LAN, 6 pkts/ms default LAN, 3 pkts/ms WAN/loss
CLIPBOARD_POLL_INTERVAL_SEC = 0.75
MAX_CAPTURE_RESTART_ATTEMPTS = 3
CAPTURE_RESTART_BACKOFF_SEC = 0.5
MIN_IDR_INTERVAL_SEC = 0.30
DEFAULT_BITRATE_KBPS = 10_000
CONSTRAINED_BITRATE_KBPS = 6_000
LOSS_WINDOW_SEC = 6.0
LOSS_BURST_THRESHOLD = 3
BITRATE_STEP_COOLDOWN_SEC = 12.0
BITRATE_RECOVERY_SEC = 25.0
PACING_RECOVERY_SEC = 20.0
UDP_SEND_QUEUE_MAXSIZE = 2


def load_paired_phone_ip() -> str:
    env_ip = os.environ.get("FOLIO_PHONE_IP", "").strip()
    if env_ip:
        ipaddress.IPv4Address(env_ip)
        return env_ip
    if PAIRED_PHONE_PATH.exists():
        raw = PAIRED_PHONE_PATH.read_text(encoding="utf-8").strip().splitlines()
        if raw and raw[0].strip():
            ip = raw[0].strip()
            ipaddress.IPv4Address(ip)
            return ip
    return DEFAULT_PAIRED_PHONE


def normalize_peer_ipv4(raw_host: str) -> Optional[str]:
    try:
        addr = ipaddress.ip_address(raw_host)
    except ValueError:
        return None
    if isinstance(addr, ipaddress.IPv4Address):
        return str(addr)
    if isinstance(addr, ipaddress.IPv6Address) and addr.ipv4_mapped is not None:
        return str(addr.ipv4_mapped)
    return None


class _UdpMediaProtocol(asyncio.DatagramProtocol):
    def __init__(self, host: "FolioLinuxHost") -> None:
        self._host = host
        self.transport: Optional[asyncio.DatagramTransport] = None

    def connection_made(self, transport: asyncio.BaseTransport) -> None:
        assert isinstance(transport, asyncio.DatagramTransport)
        self.transport = transport
        sock = transport.get_extra_info("socket")
        if sock is not None:
            try:
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 2 * 1024 * 1024)
            except OSError:
                pass

    def datagram_received(self, data: bytes, addr: Tuple[str, int]) -> None:
        self._host.on_udp_datagram(data, addr)


class FolioLinuxHost:
    def __init__(self, peer_ip: str, preferred_monitor: str = "eDP-1", host_name: str = "Citadel") -> None:
        self.peer_ip = peer_ip
        self.preferred_monitor = preferred_monitor
        self.host_name = host_name

        self.injector = UInputInjector()
        self.windows = HyprWindowController()
        self.pipeline = VideoCapturePipeline(
            on_access_unit=self._on_access_unit,
            on_capture_stopped=self._on_capture_stopped,
        )

        self._tcp_server: Optional[asyncio.AbstractServer] = None
        self._udp_protocol: Optional[_UdpMediaProtocol] = None
        self._udp_transport: Optional[asyncio.DatagramTransport] = None

        self._control_writer: Optional[asyncio.StreamWriter] = None
        self._control_ready = False
        self._udp_peer: Optional[Tuple[str, int]] = None
        self._udp_ready = False

        self._current_layout_rev: int = 1
        self._client_revision: Optional[int] = None
        self._last_resize_req: Optional[ResizeRequest] = None
        self._capture_restart_attempts: int = 0
        self._generation: int = 0
        self._capture_active: bool = False
        self._needs_keyframe: bool = True
        self._desktop_layout: Optional[DesktopLayout] = None

        self._last_heartbeat_at: float = time.monotonic()
        self._heartbeat_late: bool = False
        self._watchdog_task: Optional[asyncio.Task[None]] = None
        self._clipboard_task: Optional[asyncio.Task[None]] = None
        self._last_clipboard_seen: Optional[str] = None
        self._last_clipboard_from_phone: Optional[str] = None

        self._udp_queue: asyncio.Queue[EncodedAccessUnit] = asyncio.Queue(maxsize=UDP_SEND_QUEUE_MAXSIZE)
        self._udp_sender_task: Optional[asyncio.Task[None]] = None
        self._udp_frame_seq: int = 0
        self._pending_layout: Optional[Tuple[ResizeRequest, int]] = None
        self._layout_task: Optional[asyncio.Task[None]] = None
        self._udp_burst_size: int = UDP_BURST_SIZE_LAN
        self._target_bitrate_kbps: int = DEFAULT_BITRATE_KBPS
        self._last_idr_sent_at: float = 0.0
        self._last_pacing_drop_at: float = 0.0
        self._clean_link_since: float = 0.0
        self._idr_request_times: list[float] = []
        self._last_bitrate_step_at: float = 0.0

    async def start(self) -> None:
        loop = asyncio.get_running_loop()
        self._desktop_layout = query_desktop_layout(self.preferred_monitor)
        self.injector.update_layout(self._desktop_layout)

        self._tcp_server = await asyncio.start_server(
            self._handle_tcp_client,
            host="0.0.0.0",
            port=CONTROL_PORT,
            reuse_address=True,
        )
        self._udp_protocol = _UdpMediaProtocol(self)
        self._udp_transport, _ = await loop.create_datagram_endpoint(
            lambda: self._udp_protocol,
            local_addr=("0.0.0.0", MEDIA_PORT),
        )
        self._watchdog_task = asyncio.create_task(self._heartbeat_watchdog())
        self._udp_sender_task = asyncio.create_task(self._udp_sender_loop())
        log.info(
            "Folio Linux Host ready | peer=%s | TCP %d | UDP %d | monitor=%s | uinput=%s",
            self.peer_ip,
            CONTROL_PORT,
            MEDIA_PORT,
            self._desktop_layout.target.name if self._desktop_layout else self.preferred_monitor,
            "ready" if self.injector.ready else "unavailable",
        )

    async def stop(self) -> None:
        if self._watchdog_task is not None:
            self._watchdog_task.cancel()
        if self._udp_sender_task is not None:
            self._udp_sender_task.cancel()
            try:
                await self._udp_sender_task
            except asyncio.CancelledError:
                pass
            self._udp_sender_task = None
        await self._disconnect_client()
        await self.pipeline.stop()
        if self._tcp_server is not None:
            self._tcp_server.close()
            await self._tcp_server.wait_closed()
        if self._udp_transport is not None:
            self._udp_transport.close()
        self.injector.close()

    def _is_allowed_ip(self, raw_host: str) -> bool:
        return normalize_peer_ipv4(raw_host) == self.peer_ip

    def _send_control(self, frame: ControlFrame) -> None:
        writer = self._control_writer
        if writer is None or writer.is_closing():
            return
        try:
            writer.write(frame.encode())
        except Exception as exc:
            log.warning("Control send failed: %s", exc)

    def on_udp_datagram(self, data: bytes, addr: Tuple[str, int]) -> None:
        host, port = addr[0], addr[1]
        if not self._is_allowed_ip(host):
            return
        is_new_peer = self._udp_peer != (host, port) or not self._udp_ready
        self._udp_peer = (host, port)
        self._udp_ready = True
        if is_new_peer:
            self._needs_keyframe = True
            log.info("Phone UDP primed from %s:%d", host, port)
            if self._control_ready and self._capture_active:
                asyncio.create_task(self.pipeline.request_immediate_keyframe())

    async def _handle_tcp_client(
        self,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
    ) -> None:
        peername = writer.get_extra_info("peername")
        peer_host = peername[0] if peername else ""
        if not self._is_allowed_ip(peer_host):
            log.warning("Rejected unauthorized TCP peer: %s", peer_host)
            writer.close()
            try:
                await writer.wait_closed()
            except Exception:
                pass
            return

        sock = writer.get_extra_info("socket")
        if sock is not None:
            try:
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            except OSError:
                pass

        if self._control_writer is not None:
            await self._disconnect_client()

        self._control_writer = writer
        self._control_ready = True
        self._client_revision = None
        self._heartbeat_late = False
        self._last_heartbeat_at = time.monotonic()
        log.info("Paired phone connected on TCP from %s", peer_host)

        # Send PAIR_ACK immediately with Linux capabilities
        self._send_control(
            ControlFrame(
                type=ControlType.PAIR_ACK,
                flags=0,
                layout_rev=self._current_layout_rev,
                seq=0,
                payload=pair_ack_payload(self.host_name),
            )
        )
        self._start_clipboard_monitor()

        rx_buf = bytearray()
        try:
            while self._control_writer is writer:
                chunk = await reader.read(65536)
                if not chunk:
                    break
                if len(rx_buf) + len(chunk) > MAX_CONTROL_BUFFER_BYTES:
                    log.warning("Control buffer limit exceeded; disconnecting")
                    break
                rx_buf.extend(chunk)
                while True:
                    frame = ControlFrame.decode_from_buffer(rx_buf)
                    if frame is None:
                        break
                    await self._handle_control_frame(frame)
        except (asyncio.CancelledError, ConnectionError, OSError) as exc:
            log.info("TCP client loop ended: %s", exc)
        finally:
            if self._control_writer is writer:
                await self._disconnect_client()

    def _drain_udp_queue(self) -> None:
        while not self._udp_queue.empty():
            try:
                self._udp_queue.get_nowait()
            except asyncio.QueueEmpty:
                break

    async def _disconnect_client(self) -> None:
        self._stop_clipboard_monitor()
        self._control_ready = False
        self._udp_ready = False
        self._udp_peer = None
        self._capture_active = False
        self._needs_keyframe = True
        self._client_revision = None
        self._last_resize_req = None
        self._pending_layout = None
        self._capture_restart_attempts = 0
        self._generation += 1
        self._udp_burst_size = UDP_BURST_SIZE_LAN
        self._target_bitrate_kbps = DEFAULT_BITRATE_KBPS
        self._last_idr_sent_at = 0.0
        self._last_pacing_drop_at = 0.0
        self._clean_link_since = 0.0
        self._idr_request_times.clear()
        self._last_bitrate_step_at = 0.0
        self._drain_udp_queue()
        self.injector.release_all()

        layout_task = self._layout_task
        self._layout_task = None
        if layout_task is not None and not layout_task.done():
            layout_task.cancel()
            try:
                await layout_task
            except asyncio.CancelledError:
                pass

        writer = self._control_writer
        self._control_writer = None
        if writer is not None:
            try:
                writer.close()
                await writer.wait_closed()
            except Exception:
                pass
        await self.pipeline.stop()
        log.info("Phone disconnected; capture stopped and input released")

    async def _handle_control_frame(self, frame: ControlFrame) -> None:
        if frame.type == ControlType.HEARTBEAT_PING:
            self._last_heartbeat_at = time.monotonic()
            self._heartbeat_late = False
            pong = ControlFrame(
                type=ControlType.HEARTBEAT_PONG,
                flags=0 if self.injector.ready else 1,
                layout_rev=frame.layout_rev,
                seq=frame.seq,
                payload=frame.payload,
            )
            self._send_control(pong)
            return

        if self._heartbeat_late and frame.type in (ControlType.INPUT_POINTER, ControlType.INPUT_KEY):
            return

        if frame.type == ControlType.RESIZE_DISPLAY:
            req = ResizeRequest.decode(frame.payload)
            if req is None or not (1 <= req.width_px <= 3840 and 1 <= req.height_px <= 3840):
                return
            if self._client_revision is not None:
                if frame.layout_rev < self._client_revision:
                    return
                if (
                    frame.layout_rev == self._client_revision
                    and self._capture_active
                    and self.pipeline.running
                ):
                    return
            self._client_revision = frame.layout_rev
            self._last_resize_req = req
            self._capture_restart_attempts = 0
            self._schedule_capture(req, frame.layout_rev)

        elif frame.type == ControlType.INPUT_POINTER:
            if not self._capture_active or frame.layout_rev != self._current_layout_rev:
                return
            ev = PointerEvent.decode(frame.payload)
            if ev is not None:
                self.injector.inject_pointer(ev)

        elif frame.type == ControlType.INPUT_KEY:
            if not self._capture_active or frame.layout_rev != self._current_layout_rev:
                return
            kev = KeyEvent.decode(frame.payload)
            if kev is not None:
                self.injector.inject_key(kev.keycode, kev.modifiers, kev.is_down, kev.utf8_text)

        elif frame.type == ControlType.RELEASE_ALL_INPUT:
            self.injector.release_all()

        elif frame.type == ControlType.REQUEST_IDR:
            now = time.monotonic()
            self._idr_request_times = [t for t in self._idr_request_times if now - t <= LOSS_WINDOW_SEC]
            self._idr_request_times.append(now)
            if len(self._idr_request_times) >= LOSS_BURST_THRESHOLD:
                self._last_pacing_drop_at = now
                self._clean_link_since = 0.0
                if self._udp_burst_size != UDP_BURST_SIZE_WAN:
                    self._udp_burst_size = UDP_BURST_SIZE_WAN
                    log.info("WAN/loss burst detected; stepping UDP pacing down to %d pkts/ms", self._udp_burst_size)
                if (
                    self._target_bitrate_kbps > CONSTRAINED_BITRATE_KBPS
                    and self._last_resize_req is not None
                    and now - self._last_bitrate_step_at >= BITRATE_STEP_COOLDOWN_SEC
                ):
                    self._target_bitrate_kbps = CONSTRAINED_BITRATE_KBPS
                    self._last_bitrate_step_at = now
                    log.info("Stepping encoder bitrate down to %d kbps for smooth WAN recovery", self._target_bitrate_kbps)
                    self._schedule_capture(self._last_resize_req, self._current_layout_rev)
                    return
            if now - self._last_idr_sent_at < MIN_IDR_INTERVAL_SEC:
                return
            self._last_idr_sent_at = now
            log.info("REQUEST_IDR rev=%d", self._current_layout_rev)
            self._needs_keyframe = True
            await self.pipeline.request_immediate_keyframe()

        elif frame.type == ControlType.WINDOW_LIST_REQ:
            target_mon_id = self._desktop_layout.target.monitor_id if self._desktop_layout else 0
            payload = await asyncio.to_thread(self.windows.list_windows, target_mon_id)
            self._send_control(
                ControlFrame(
                    type=ControlType.WINDOW_LIST_RESP,
                    layout_rev=self._current_layout_rev,
                    seq=frame.seq,
                    payload=payload,
                )
            )

        elif frame.type == ControlType.BRING_WINDOW:
            if len(frame.payload) < 4:
                return
            (wid,) = struct.unpack_from("!I", frame.payload, 0)
            target_mon_id = self._desktop_layout.target.monitor_id if self._desktop_layout else 0
            moved = await asyncio.to_thread(self.windows.bring_window, wid, target_mon_id)
            log.info("BRING_WINDOW id=%d success=%s", wid, moved)
            payload = await asyncio.to_thread(self.windows.list_windows, target_mon_id)
            self._send_control(
                ControlFrame(
                    type=ControlType.WINDOW_LIST_RESP,
                    layout_rev=self._current_layout_rev,
                    seq=frame.seq,
                    payload=payload,
                )
            )

        elif frame.type == ControlType.CLIPBOARD_SYNC:
            if frame.flags == 1:
                text = await asyncio.to_thread(self._read_wayland_clipboard)
                payload = capped_utf8(text.encode("utf-8"))
                self._send_control(
                    ControlFrame(
                        type=ControlType.CLIPBOARD_SYNC,
                        layout_rev=self._current_layout_rev,
                        seq=frame.seq,
                        payload=payload,
                    )
                )
            else:
                raw = capped_utf8(frame.payload)
                try:
                    text = raw.decode("utf-8")
                except UnicodeDecodeError:
                    return
                self._last_clipboard_from_phone = text
                self._last_clipboard_seen = text
                await asyncio.to_thread(self._write_wayland_clipboard, text)
                log.info("Synced clipboard from phone (%d bytes)", len(raw))

        elif frame.type == ControlType.STREAM_FEEDBACK:
            fb = StreamFeedback.decode(frame.payload)
            if fb is None:
                return
            now = time.monotonic()
            if fb.loss_permille >= 20 or fb.rtt_ms >= 35:
                self._last_pacing_drop_at = now
                self._clean_link_since = 0.0
                if self._udp_burst_size != UDP_BURST_SIZE_WAN:
                    self._udp_burst_size = UDP_BURST_SIZE_WAN
                    log.info(
                        "STREAM_FEEDBACK (rtt=%dms loss=%.1f%%): stepping UDP pacing down to %d pkts/ms",
                        fb.rtt_ms,
                        fb.loss_permille / 10.0,
                        self._udp_burst_size,
                    )
                if (
                    fb.loss_permille >= 40
                    and self._target_bitrate_kbps > CONSTRAINED_BITRATE_KBPS
                    and self._last_resize_req is not None
                    and now - self._last_bitrate_step_at >= BITRATE_STEP_COOLDOWN_SEC
                ):
                    self._target_bitrate_kbps = CONSTRAINED_BITRATE_KBPS
                    self._last_bitrate_step_at = now
                    log.info(
                        "STREAM_FEEDBACK (loss=%.1f%%): stepping bitrate down to %d kbps",
                        fb.loss_permille / 10.0,
                        self._target_bitrate_kbps,
                    )
                    self._schedule_capture(self._last_resize_req, self._current_layout_rev)
            elif fb.loss_permille == 0:
                if self._clean_link_since == 0.0:
                    self._clean_link_since = now
                if 0 <= fb.rtt_ms <= 15 and self._udp_burst_size < UDP_BURST_SIZE_LAN_MAX:
                    self._udp_burst_size = UDP_BURST_SIZE_LAN_MAX
                    log.info(
                        "STREAM_FEEDBACK (clean LAN rtt=%dms): raising UDP pacing to %d pkts/ms",
                        fb.rtt_ms,
                        self._udp_burst_size,
                    )
                if (
                    self._target_bitrate_kbps < DEFAULT_BITRATE_KBPS
                    and self._last_resize_req is not None
                    and now - self._clean_link_since >= BITRATE_RECOVERY_SEC
                    and now - self._last_bitrate_step_at >= BITRATE_STEP_COOLDOWN_SEC
                ):
                    self._target_bitrate_kbps = DEFAULT_BITRATE_KBPS
                    self._last_bitrate_step_at = now
                    log.info(
                        "STREAM_FEEDBACK (clean link %.0fs): restoring bitrate to %d kbps",
                        now - self._clean_link_since,
                        self._target_bitrate_kbps,
                    )
                    self._schedule_capture(self._last_resize_req, self._current_layout_rev)
            else:
                self._clean_link_since = 0.0

        elif frame.type == ControlType.AGENT_STOP:
            self.injector.release_all()
            self._send_control(
                ControlFrame(
                    type=ControlType.AGENT_STOP_ACK,
                    layout_rev=self._current_layout_rev,
                    seq=frame.seq,
                )
            )

    def _schedule_capture(self, req: ResizeRequest, layout_rev: int) -> None:
        self._current_layout_rev = layout_rev
        self._generation += 1
        self._capture_active = False
        self._needs_keyframe = True
        self._drain_udp_queue()
        self.injector.release_all()
        self._pending_layout = (req, layout_rev)
        if self._layout_task is None or self._layout_task.done():
            self._layout_task = asyncio.create_task(self._run_layout_loop())

    async def _run_layout_loop(self) -> None:
        try:
            while self._pending_layout is not None and self._control_ready:
                req, layout_rev = self._pending_layout
                self._pending_layout = None
                gen = self._generation
                try:
                    await self._configure_capture(req, layout_rev, gen=gen)
                except asyncio.CancelledError:
                    raise
                except Exception as exc:
                    log.error("Capture configuration failed rev=%d gen=%d: %s", layout_rev, gen, exc)
        except asyncio.CancelledError:
            pass

    async def _configure_capture(
        self,
        req: ResizeRequest,
        layout_rev: int,
        gen: Optional[int] = None,
    ) -> None:
        if gen is None:
            self._current_layout_rev = layout_rev
            self._generation += 1
            gen = self._generation
            self._capture_active = False
            self._needs_keyframe = True
            self._drain_udp_queue()
            self.injector.release_all()

        layout = await asyncio.to_thread(query_desktop_layout, self.preferred_monitor)
        if self._generation != gen or not self._control_ready:
            return
        self._desktop_layout = layout
        self.injector.update_layout(layout)

        if layout is not None:
            mon_name = layout.target.name
            mon_w = layout.target.pixel_width
            mon_h = layout.target.pixel_height
        else:
            mon_name = self.preferred_monitor
            mon_w, mon_h = 1920, 1200

        factor = min(1.0, req.width_px / mon_w, req.height_px / mon_h)
        cap_w = max(2, int(mon_w * factor) // 2 * 2)
        cap_h = max(2, int(mon_h * factor) // 2 * 2)
        fps = max(30, min(120, req.fps or 60))

        await self.pipeline.start(
            monitor=mon_name,
            width=cap_w,
            height=cap_h,
            fps=fps,
            layout_rev=layout_rev,
            generation=gen,
            bitrate_kbps=self._target_bitrate_kbps,
        )
        if self._generation == gen and self._control_ready:
            self._capture_active = True
        elif self._pending_layout is None:
            await self.pipeline.stop()

    async def _on_capture_stopped(
        self,
        generation: int,
        layout_rev: int,
        returncode: Optional[int],
    ) -> None:
        if not self._control_ready or generation != self._generation:
            return
        self._capture_active = False
        req = self._last_resize_req
        if req is None:
            return
        if self._capture_restart_attempts >= MAX_CAPTURE_RESTART_ATTEMPTS:
            log.error(
                "gpu-screen-recorder exited (rc=%s) rev=%d; max %d auto-restart attempts reached",
                returncode,
                layout_rev,
                MAX_CAPTURE_RESTART_ATTEMPTS,
            )
            return
        self._capture_restart_attempts += 1
        attempt = self._capture_restart_attempts
        log.warning(
            "gpu-screen-recorder exited unexpectedly (rc=%s) rev=%d; restarting (%d/%d) in %.1fs",
            returncode,
            layout_rev,
            attempt,
            MAX_CAPTURE_RESTART_ATTEMPTS,
            CAPTURE_RESTART_BACKOFF_SEC,
        )
        await asyncio.sleep(CAPTURE_RESTART_BACKOFF_SEC)
        if not self._control_ready or generation != self._generation:
            return
        self._schedule_capture(req, layout_rev)

    async def _on_access_unit(self, unit: EncodedAccessUnit) -> None:
        """Non-blocking handoff from capture pipe reader to the UDP sender task."""
        if not self._control_ready or not self._udp_ready or self._udp_peer is None:
            return
        if unit.generation != self._generation:
            return
        if self._needs_keyframe and not unit.is_keyframe:
            return
        if self._udp_queue.full():
            if unit.is_keyframe:
                self._drain_udp_queue()
                self._udp_queue.put_nowait(unit)
            else:
                # Drop non-keyframe under backpressure and wait for the next IDR
                # so pipe backlog never accumulates and HEVC DPB stays intact.
                self._needs_keyframe = True
            return
        self._udp_queue.put_nowait(unit)

    async def _udp_sender_loop(self) -> None:
        try:
            while True:
                unit = await self._udp_queue.get()
                if not self._control_ready or not self._udp_ready or self._udp_peer is None:
                    continue
                if unit.generation != self._generation:
                    continue
                if self._needs_keyframe and not unit.is_keyframe:
                    continue
                transport = self._udp_transport
                if transport is None or transport.is_closing():
                    continue

                flags = MediaFlags.NONE
                if unit.is_hevc:
                    flags |= MediaFlags.HEVC
                if unit.is_keyframe:
                    flags |= MediaFlags.KEYFRAME

                self._udp_frame_seq = (self._udp_frame_seq + 1) & 0xFFFFFFFF
                frame_seq = self._udp_frame_seq

                packets = KiriFec.slice_frame(
                    frame_data=unit.annex_b,
                    flags=flags,
                    layout_rev=unit.layout_rev,
                    frame_seq=frame_seq,
                    timestamp_us=unit.timestamp_us,
                    include_parity=True,
                    slice_payload=FOLD_VIDEO_SLICE_PAYLOAD,
                )
                if not packets:
                    continue

                if (
                    self._udp_burst_size < UDP_BURST_SIZE_LAN
                    and self._last_pacing_drop_at > 0.0
                    and time.monotonic() - self._last_pacing_drop_at >= PACING_RECOVERY_SEC
                ):
                    self._udp_burst_size = UDP_BURST_SIZE_LAN
                    log.info("Clean link sustained; restoring UDP pacing to %d pkts/ms", self._udp_burst_size)

                peer = self._udp_peer
                burst_size = self._udp_burst_size
                aborted = False
                for start in range(0, len(packets), burst_size):
                    if (
                        not self._control_ready
                        or not self._udp_ready
                        or self._udp_peer != peer
                        or unit.generation != self._generation
                    ):
                        aborted = True
                        break
                    for pkt in packets[start : start + burst_size]:
                        transport.sendto(pkt.encode(), peer)
                    if start + burst_size < len(packets):
                        await asyncio.sleep(UDP_BURST_INTERVAL_SEC)
                if not aborted and self._needs_keyframe and unit.is_keyframe:
                    log.info(
                        "First UDP keyframe sent rev=%d seq=%d bytes=%d packets=%d",
                        unit.layout_rev,
                        frame_seq,
                        len(unit.annex_b),
                        len(packets),
                    )
                    self._needs_keyframe = False
                    self._capture_restart_attempts = 0
        except asyncio.CancelledError:
            pass

    async def _heartbeat_watchdog(self) -> None:
        try:
            while True:
                await asyncio.sleep(0.25)
                if self._control_writer is None:
                    continue
                silence = time.monotonic() - self._last_heartbeat_at
                if silence > 0.5 and not self._heartbeat_late:
                    self._heartbeat_late = True
                    self.injector.release_all()
                if silence > 2.0:
                    log.warning("Heartbeat timed out (%.2fs); disconnecting phone", silence)
                    await self._disconnect_client()
        except asyncio.CancelledError:
            pass

    def _start_clipboard_monitor(self) -> None:
        self._stop_clipboard_monitor()
        self._last_clipboard_from_phone = None
        self._last_clipboard_seen = None
        self._clipboard_task = asyncio.create_task(self._clipboard_loop())

    def _stop_clipboard_monitor(self) -> None:
        if self._clipboard_task is not None and not self._clipboard_task.done():
            self._clipboard_task.cancel()
        self._clipboard_task = None

    async def _clipboard_loop(self) -> None:
        try:
            initial = await asyncio.to_thread(self._read_wayland_clipboard)
            if self._last_clipboard_seen is None:
                self._last_clipboard_seen = initial
            while self._control_ready:
                await asyncio.sleep(CLIPBOARD_POLL_INTERVAL_SEC)
                if not self._control_ready:
                    break
                text = await asyncio.to_thread(self._read_wayland_clipboard)
                if not text or text == self._last_clipboard_seen:
                    continue
                self._last_clipboard_seen = text
                if text == self._last_clipboard_from_phone:
                    self._last_clipboard_from_phone = None
                    continue
                self._last_clipboard_from_phone = None
                payload = capped_utf8(text.encode("utf-8"))
                if payload:
                    self._send_control(
                        ControlFrame(
                            type=ControlType.CLIPBOARD_SYNC,
                            layout_rev=self._current_layout_rev,
                            seq=0,
                            payload=payload,
                        )
                    )
        except asyncio.CancelledError:
            pass

    @staticmethod
    def _read_wayland_clipboard() -> str:
        try:
            proc = subprocess.run(
                ["wl-paste", "--no-newline", "--type", "text/plain;charset=utf-8"],
                capture_output=True,
                timeout=1.0,
                check=False,
            )
            if proc.returncode != 0:
                proc = subprocess.run(
                    ["wl-paste", "--no-newline"],
                    capture_output=True,
                    timeout=1.0,
                    check=False,
                )
            if proc.returncode == 0 and proc.stdout:
                return capped_utf8(proc.stdout).decode("utf-8", errors="ignore")
        except (OSError, subprocess.SubprocessError):
            pass
        return ""

    @staticmethod
    def _reap_process(proc: subprocess.Popen[bytes]) -> None:
        try:
            proc.wait()
        except Exception:
            pass

    @classmethod
    def _write_wayland_clipboard(cls, text: str) -> None:
        try:
            proc = subprocess.Popen(
                ["wl-copy", "--type", "text/plain;charset=utf-8"],
                stdin=subprocess.PIPE,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            assert proc.stdin is not None
            proc.stdin.write(capped_utf8(text.encode("utf-8")))
            proc.stdin.close()
            threading.Thread(target=cls._reap_process, args=(proc,), daemon=True).start()
        except OSError as exc:
            log.warning("wl-copy failed: %s", exc)


def detect_tailscale_ipv4() -> Optional[str]:
    try:
        res = subprocess.run(
            ["tailscale", "ip", "-4"],
            capture_output=True,
            text=True,
            timeout=2.0,
            check=False,
        )
        if res.returncode == 0:
            for line in res.stdout.splitlines():
                candidate = line.strip()
                try:
                    addr = ipaddress.IPv4Address(candidate)
                    if addr in ipaddress.IPv4Network("100.64.0.0/10"):
                        return str(addr)
                except ValueError:
                    continue
    except OSError:
        pass
    return None


def save_paired_phone_ip(raw_ip: str) -> str:
    addr = ipaddress.IPv4Address(raw_ip.strip())
    if addr not in ipaddress.IPv4Network("100.64.0.0/10"):
        raise ValueError(f"Expected a Tailscale IPv4 in 100.64.0.0/10, got {addr}")
    PAIRED_PHONE_PATH.parent.mkdir(parents=True, exist_ok=True)
    PAIRED_PHONE_PATH.write_text(f"{addr}\n", encoding="utf-8")
    os.chmod(PAIRED_PHONE_PATH, 0o600)
    return str(addr)


async def _main() -> None:
    import argparse

    parser = argparse.ArgumentParser(description="Folio Linux Host (KiriWire v1)")
    parser.add_argument("--pair", metavar="PHONE_TAILSCALE_IP", help="Save paired phone Tailscale IPv4 and start")
    parser.add_argument("--name", metavar="HOST_NAME", help="Display name advertised to Folio Android")
    parser.add_argument("--monitor", metavar="OUTPUT", help="Preferred Hyprland output (e.g. eDP-1)")
    args = parser.parse_args()

    if args.pair:
        saved = save_paired_phone_ip(args.pair)
        log.info("Saved paired phone Tailscale IPv4: %s -> %s", saved, PAIRED_PHONE_PATH)

    peer_ip = load_paired_phone_ip()
    if not peer_ip:
        log.error(
            "No paired phone IP configured. Run with --pair <phone-tailscale-ip> or set FOLIO_PHONE_IP."
        )
        raise SystemExit(2)

    default_name = socket.gethostname().split(".")[0] or "Linux"
    monitor = (args.monitor or os.environ.get("FOLIO_MONITOR", "eDP-1")).strip() or "eDP-1"
    host_name = (args.name or os.environ.get("FOLIO_HOST_NAME", default_name)).strip() or default_name
    local_ts = detect_tailscale_ipv4()
    if local_ts:
        log.info("Add this machine in Folio Android (+ Add machine): name=%s ip=%s", host_name, local_ts)

    host = FolioLinuxHost(peer_ip=peer_ip, preferred_monitor=monitor, host_name=host_name)
    await host.start()

    stop_event = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        loop.add_signal_handler(sig, stop_event.set)

    await stop_event.wait()
    await host.stop()


if __name__ == "__main__":
    asyncio.run(_main())
