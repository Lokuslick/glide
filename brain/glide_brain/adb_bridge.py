"""Optional USB / Wi-Fi ADB bridge for controlling Android directly from a desktop.

Lets developers run Glide or its MCP server against any Android phone or emulator
even before installing the native Android APK.
"""

from __future__ import annotations

import re
import subprocess
import time
import xml.etree.ElementTree as ET

from .protocol import ActionCommand, Bounds, UiElement, UiSnapshot

_BOUNDS_RE = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")


def parse_uiautomator_xml(xml_text: str, package_hint: str = "") -> UiSnapshot:
    """Convert ``uiautomator dump`` XML into Glide's compact ``UiSnapshot``."""
    root = ET.fromstring(xml_text)
    elements: list[UiElement] = []
    next_id = 1
    pkg = package_hint

    for node in root.iter("node"):
        attrib = node.attrib
        if not pkg:
            pkg = attrib.get("package", "")
        text = attrib.get("text", "")
        desc = attrib.get("content-desc", "")
        view_id = attrib.get("resource-id", "")
        clickable = attrib.get("clickable") == "true"
        scrollable = attrib.get("scrollable") == "true"
        editable = "EditText" in attrib.get("class", "")
        checkable = attrib.get("checkable") == "true"
        checked = attrib.get("checked") == "true"
        focused = attrib.get("focused") == "true"
        is_password = attrib.get("password") == "true"
        enabled = attrib.get("enabled", "true") == "true"

        if not (text or desc or clickable or editable or scrollable):
            continue

        m = _BOUNDS_RE.match(attrib.get("bounds", ""))
        bounds = Bounds(int(m.group(1)), int(m.group(2)), int(m.group(3)), int(m.group(4))) if m else Bounds()
        if bounds.width <= 0 or bounds.height <= 0:
            continue

        elements.append(
            UiElement(
                id=next_id,
                class_name=attrib.get("class", ""),
                text=text,
                content_desc=desc,
                view_id=view_id,
                bounds=bounds,
                clickable=clickable,
                editable=editable,
                scrollable=scrollable,
                checkable=checkable,
                checked=checked,
                focused=focused,
                is_password=is_password,
                enabled=enabled,
            )
        )
        next_id += 1

    return UiSnapshot(
        package_name=pkg,
        elements=elements,
        timestamp_ms=int(time.time() * 1000),
    )


class AdbBridge:
    """Minimal wrapper around ``adb`` CLI."""

    def __init__(self, serial: str | None = None, adb_bin: str = "adb"):
        self.serial = serial
        self.adb_bin = adb_bin

    def _base_cmd(self) -> list[str]:
        cmd = [self.adb_bin]
        if self.serial:
            cmd.extend(["-s", self.serial])
        return cmd

    def _run(self, *args: str, timeout: float = 15.0) -> str:
        proc = subprocess.run(
            [*self._base_cmd(), *args],
            check=True,
            capture_output=True,
            text=True,
            timeout=timeout,
        )
        return proc.stdout

    def observe(self) -> UiSnapshot:
        xml_text = self._run("exec-out", "uiautomator", "dump", "/dev/tty")
        start = xml_text.find("<?xml")
        if start == -1:
            start = xml_text.find("<hierarchy")
        if start != -1:
            xml_text = xml_text[start:]
        end = xml_text.rfind("</hierarchy>")
        if end != -1:
            xml_text = xml_text[: end + len("</hierarchy>")]
        snapshot = parse_uiautomator_xml(xml_text)
        try:
            wm = self._run("shell", "wm", "size")
            m = re.search(r"(\d+)x(\d+)", wm)
            if m:
                snapshot.screen_width = int(m.group(1))
                snapshot.screen_height = int(m.group(2))
        except Exception:
            pass
        return snapshot

    def execute(self, cmd: ActionCommand, snapshot: UiSnapshot) -> str:
        verb = cmd.verb.upper()
        if verb == "TAP":
            x, y = self._resolve_xy(cmd, snapshot)
            self._run("shell", "input", "tap", str(x), str(y))
            return f"tapped ({x}, {y})"
        if verb == "LONG_PRESS":
            x, y = self._resolve_xy(cmd, snapshot)
            self._run("shell", "input", "swipe", str(x), str(y), str(x), str(y), "650")
            return f"long-pressed ({x}, {y})"
        if verb == "TYPE":
            if cmd.target_id is not None:
                el = snapshot.find_element(cmd.target_id)
                if el:
                    self._run("shell", "input", "tap", str(el.bounds.center_x), str(el.bounds.center_y))
            safe_text = (cmd.text or "").replace(" ", "%s")
            self._run("shell", "input", "text", safe_text)
            return f"typed {len(cmd.text or '')} chars"
        if verb == "SCROLL":
            w, h = snapshot.screen_width, snapshot.screen_height
            cx, cy = w // 2, h // 2
            span = h // 3
            coords = {
                "down": (cx, cy + span // 2, cx, cy - span // 2),
                "up": (cx, cy - span // 2, cx, cy + span // 2),
                "left": (w // 4, cy, (w * 3) // 4, cy),
                "right": ((w * 3) // 4, cy, w // 4, cy),
            }.get(cmd.direction or "down", (cx, cy + span // 2, cx, cy - span // 2))
            self._run("shell", "input", "swipe", *(str(v) for v in coords), "300")
            return f"scrolled {cmd.direction or 'down'}"
        if verb == "SWIPE":
            self._run(
                "shell",
                "input",
                "swipe",
                str(cmd.x or 0),
                str(cmd.y or 0),
                str(cmd.x2 or 0),
                str(cmd.y2 or 0),
                str(cmd.duration_ms or 300),
            )
            return "swiped"
        if verb == "BACK":
            self._run("shell", "input", "keyevent", "KEYCODE_BACK")
            return "back"
        if verb == "HOME":
            self._run("shell", "input", "keyevent", "KEYCODE_HOME")
            return "home"
        if verb == "RECENTS":
            self._run("shell", "input", "keyevent", "KEYCODE_APP_SWITCH")
            return "recents"
        if verb == "NOTIFICATIONS":
            self._run("shell", "cmd", "statusbar", "expand-notifications")
            return "notifications"
        if verb == "QUICK_SETTINGS":
            self._run("shell", "cmd", "statusbar", "expand-settings")
            return "quick_settings"
        if verb == "LAUNCH" and cmd.text:
            self._run("shell", "monkey", "-p", cmd.text, "-c", "android.intent.category.LAUNCHER", "1")
            return f"launched {cmd.text}"
        if verb == "WAIT":
            time.sleep((cmd.duration_ms or 500) / 1000.0)
            return f"waited {cmd.duration_ms or 500}ms"
        if verb in {"SAY", "DONE", "ASK", "OPEN"}:
            return cmd.text or verb
        return f"ignored {verb}"

    @staticmethod
    def _resolve_xy(cmd: ActionCommand, snapshot: UiSnapshot) -> tuple[int, int]:
        if cmd.target_id is not None:
            el = snapshot.find_element(cmd.target_id)
            if el is None:
                raise ValueError(f"Element #{cmd.target_id} not found in snapshot")
            return el.bounds.center_x, el.bounds.center_y
        return cmd.x or 0, cmd.y or 0
