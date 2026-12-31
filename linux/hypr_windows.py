"""Hyprland window enumeration and focus controller.

Produces the exact WindowSnapshot JSON schema expected by Folio Android/macOS
(matching macos/Sources/KiriHost/WindowController.swift).
"""

from __future__ import annotations

import json
import subprocess
import zlib
from dataclasses import dataclass
from typing import Dict, List, Optional, Tuple


# High bit of UInt32 windowID in BRING_WINDOW: instructs Hyprland to switch workspace.
WORKSPACE_SWITCH_FLAG = 0x80000000
MAX_WORKSPACES = 12


@dataclass(slots=True)
class MonitorGeometry:
    monitor_id: int
    name: str
    pixel_width: int
    pixel_height: int
    refresh_rate: float
    logical_x: float
    logical_y: float
    logical_width: float
    logical_height: float
    scale: float
    focused: bool


@dataclass(slots=True)
class DesktopLayout:
    target: MonitorGeometry
    min_x: float
    min_y: float
    total_width: float
    total_height: float


def _run_hyprctl_json(args: List[str], timeout: float = 1.5) -> Optional[object]:
    try:
        proc = subprocess.run(
            ["hyprctl", *args, "-j"],
            capture_output=True,
            text=True,
            timeout=timeout,
            check=False,
        )
        if proc.returncode != 0 or not proc.stdout.strip():
            return None
        return json.loads(proc.stdout)
    except (OSError, subprocess.SubprocessError, json.JSONDecodeError):
        return None


def query_desktop_layout(preferred_monitor: str = "eDP-1") -> Optional[DesktopLayout]:
    raw = _run_hyprctl_json(["monitors"])
    if not isinstance(raw, list) or not raw:
        return None

    monitors: List[MonitorGeometry] = []
    for item in raw:
        if not isinstance(item, dict) or item.get("disabled"):
            continue
        pw = int(item.get("width", 0))
        ph = int(item.get("height", 0))
        scale = float(item.get("scale", 1.0) or 1.0)
        transform = int(item.get("transform", 0))
        if transform in (1, 3, 5, 7):
            pw, ph = ph, pw
        lx = float(item.get("x", 0))
        ly = float(item.get("y", 0))
        lw = pw / scale if scale > 0 else float(pw)
        lh = ph / scale if scale > 0 else float(ph)
        monitors.append(
            MonitorGeometry(
                monitor_id=int(item.get("id", 0)),
                name=str(item.get("name", "")),
                pixel_width=pw,
                pixel_height=ph,
                refresh_rate=float(item.get("refreshRate", 60.0) or 60.0),
                logical_x=lx,
                logical_y=ly,
                logical_width=lw,
                logical_height=lh,
                scale=scale,
                focused=bool(item.get("focused", False)),
            )
        )

    if not monitors:
        return None

    target = next((m for m in monitors if m.name == preferred_monitor), None)
    if target is None:
        target = next((m for m in monitors if m.focused), monitors[0])

    min_x = min(m.logical_x for m in monitors)
    min_y = min(m.logical_y for m in monitors)
    max_x = max(m.logical_x + m.logical_width for m in monitors)
    max_y = max(m.logical_y + m.logical_height for m in monitors)

    return DesktopLayout(
        target=target,
        min_x=min_x,
        min_y=min_y,
        total_width=max(1.0, max_x - min_x),
        total_height=max(1.0, max_y - min_y),
    )


class HyprWindowController:
    """Enumerates Hyprland clients and focuses windows by Kiri UInt32 windowID."""

    def __init__(self) -> None:
        self._id_to_address: Dict[int, str] = {}

    @staticmethod
    def _address_to_u32(address: str) -> int:
        # Deterministic non-zero 31-bit ID derived from Hyprland window address.
        # Bit 31 is reserved for WORKSPACE_SWITCH_FLAG so real windows never collide.
        val = zlib.crc32(address.encode("utf-8")) & 0x7FFFFFFF
        return val if val != 0 else 1

    def list_windows(self, target_monitor_id: int = 0) -> bytes:
        clients = _run_hyprctl_json(["clients"])
        active = _run_hyprctl_json(["activewindow"])
        raw_workspaces = _run_hyprctl_json(["workspaces"])
        monitors = _run_hyprctl_json(["monitors"])

        front_class = ""
        front_addr = ""
        if isinstance(active, dict):
            front_class = str(active.get("class") or active.get("initialClass") or "")
            front_addr = str(active.get("address") or "")

        active_ws_id = -1
        if isinstance(monitors, list):
            for mon in monitors:
                if not isinstance(mon, dict):
                    continue
                try:
                    mon_id = int(mon.get("id", -1))
                except (TypeError, ValueError):
                    continue
                if mon_id == target_monitor_id:
                    aw = mon.get("activeWorkspace")
                    if isinstance(aw, dict):
                        try:
                            active_ws_id = int(aw.get("id", -1))
                        except (TypeError, ValueError):
                            active_ws_id = -1
                    break
        if active_ws_id < 0:
            active_ws = _run_hyprctl_json(["activeworkspace"])
            if isinstance(active_ws, dict):
                try:
                    active_ws_id = int(active_ws.get("id", -1))
                except (TypeError, ValueError):
                    active_ws_id = -1

        workspaces: List[dict] = []
        if isinstance(raw_workspaces, list):
            for ws in raw_workspaces:
                if not isinstance(ws, dict):
                    continue
                try:
                    ws_id = int(ws.get("id", 0))
                except (TypeError, ValueError):
                    continue
                if ws_id < 1:
                    continue
                ws_name = str(ws.get("name") or ws_id)[:32]
                try:
                    win_count = max(0, int(ws.get("windows", 0)))
                except (TypeError, ValueError):
                    win_count = 0
                workspaces.append(
                    {
                        "id": ws_id,
                        "name": ws_name,
                        "active": ws_id == active_ws_id,
                        "windows": win_count,
                    }
                )
            workspaces.sort(key=lambda item: item["id"])
            workspaces = workspaces[:MAX_WORKSPACES]

        entries: List[Tuple[bool, bool, int, dict]] = []
        new_map: Dict[int, str] = {}

        if isinstance(clients, list):
            for c in clients:
                if not isinstance(c, dict):
                    continue
                if not c.get("mapped", True) or c.get("hidden", False):
                    continue
                addr = str(c.get("address") or "")
                if not addr:
                    continue
                size = c.get("size") or [0, 0]
                if len(size) >= 2 and (int(size[0]) < 120 or int(size[1]) < 80):
                    continue

                wid = self._address_to_u32(addr)
                while wid in new_map and new_map[wid] != addr:
                    wid = ((wid + 1) & 0x7FFFFFFF) or 1
                new_map[wid] = addr

                app_class = str(c.get("class") or c.get("initialClass") or "Window")
                title = str(c.get("title") or app_class)
                pid = int(c.get("pid", 0))
                mon_id = int(c.get("monitor", -1))
                on_target = mon_id == target_monitor_id
                is_front = addr == front_addr

                ws_obj = c.get("workspace")
                win_ws_id = 0
                win_ws_name = ""
                if isinstance(ws_obj, dict):
                    try:
                        win_ws_id = int(ws_obj.get("id", 0))
                    except (TypeError, ValueError):
                        win_ws_id = 0
                    win_ws_name = str(
                        ws_obj.get("name") or (win_ws_id if win_ws_id > 0 else "")
                    )[:32]

                entry = {
                    "windowID": wid,
                    "pid": pid,
                    "appName": app_class[:64],
                    "bundleID": app_class[:64],
                    "title": title[:64],
                    "onTargetDisplay": on_target,
                    "workspaceId": win_ws_id,
                    "workspaceName": win_ws_name,
                }
                entries.append((is_front, on_target, wid, entry))

        self._id_to_address = new_map
        entries.sort(key=lambda item: (not item[0], not item[1], item[2]))
        selected = [item[3] for item in entries[:24]]

        def encode_snap(wins: List[dict]) -> bytes:
            snap = {
                "frontmostBundleID": front_class[:64],
                "frontmostAppName": front_class[:64],
                "windows": wins,
                "workspaces": workspaces,
            }
            return json.dumps(snap, separators=(",", ":")).encode("utf-8")

        encoded = encode_snap(selected)
        while selected and len(encoded) > 32_768:
            selected.pop()
            encoded = encode_snap(selected)
        return encoded

    @staticmethod
    def _dispatch_ok(args: List[str], timeout: float = 1.5) -> bool:
        try:
            proc = subprocess.run(
                ["hyprctl", "dispatch", *args],
                capture_output=True,
                text=True,
                timeout=timeout,
                check=False,
            )
            return proc.returncode == 0 and proc.stdout.strip() == "ok"
        except (OSError, subprocess.SubprocessError):
            return False

    def bring_window(self, window_id: int, target_monitor_id: Optional[int] = None) -> bool:
        if (window_id & WORKSPACE_SWITCH_FLAG) != 0:
            ws_id = window_id & 0x7FFFFFFF
            if ws_id <= 0:
                return False
            if target_monitor_id is not None:
                monitors = _run_hyprctl_json(["monitors"])
                if isinstance(monitors, list):
                    for mon in monitors:
                        if not isinstance(mon, dict):
                            continue
                        try:
                            mon_id = int(mon.get("id", -1))
                        except (TypeError, ValueError):
                            continue
                        if mon_id == target_monitor_id:
                            if not mon.get("focused", False):
                                mon_target = str(mon.get("name") or target_monitor_id)
                                self._dispatch_ok(["focusmonitor", mon_target])
                            break
            return self._dispatch_ok(["workspace", str(ws_id)])

        addr = self._id_to_address.get(window_id)
        if not addr:
            # Refresh once in case window list wasn't queried recently
            self.list_windows(target_monitor_id if target_monitor_id is not None else 0)
            addr = self._id_to_address.get(window_id)
        if not addr:
            return False
        return self._dispatch_ok(["focuswindow", f"address:{addr}"])
