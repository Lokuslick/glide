"""Shared line-by-line Action DSL and UI snapshot types for Glide.

This mirrors ``ActionProtocol.kt`` in the Android app so both sides parse,
validate, and execute identical commands.
"""

from __future__ import annotations

import re
import shlex
from dataclasses import dataclass, field
from typing import Any


@dataclass
class Bounds:
    left: int = 0
    top: int = 0
    right: int = 0
    bottom: int = 0

    @property
    def center_x(self) -> int:
        return (self.left + self.right) // 2

    @property
    def center_y(self) -> int:
        return (self.top + self.bottom) // 2

    @property
    def width(self) -> int:
        return max(0, self.right - self.left)

    @property
    def height(self) -> int:
        return max(0, self.bottom - self.top)

    @classmethod
    def from_dict(cls, raw: dict[str, Any] | list[int] | None) -> "Bounds":
        if raw is None:
            return cls()
        if isinstance(raw, list) and len(raw) == 4:
            return cls(int(raw[0]), int(raw[1]), int(raw[2]), int(raw[3]))
        if isinstance(raw, dict):
            return cls(
                left=int(raw.get("left", raw.get("x1", 0))),
                top=int(raw.get("top", raw.get("y1", 0))),
                right=int(raw.get("right", raw.get("x2", 0))),
                bottom=int(raw.get("bottom", raw.get("y2", 0))),
            )
        return cls()

    def to_dict(self) -> dict[str, int]:
        return {
            "left": self.left,
            "top": self.top,
            "right": self.right,
            "bottom": self.bottom,
        }


@dataclass
class UiElement:
    id: int
    class_name: str = ""
    text: str = ""
    content_desc: str = ""
    view_id: str = ""
    bounds: Bounds = field(default_factory=Bounds)
    clickable: bool = False
    editable: bool = False
    scrollable: bool = False
    checkable: bool = False
    checked: bool = False
    focused: bool = False
    is_password: bool = False
    enabled: bool = True
    redacted: bool = False

    def label(self) -> str:
        if self.redacted:
            return "[REDACTED]"
        return (self.text or self.content_desc or self.view_id or self.class_name).strip()

    @classmethod
    def from_dict(cls, raw: dict[str, Any], fallback_id: int = 1) -> "UiElement":
        return cls(
            id=int(raw.get("id", fallback_id)),
            class_name=str(raw.get("class_name", raw.get("className", ""))),
            text=str(raw.get("text", "")),
            content_desc=str(raw.get("content_desc", raw.get("contentDesc", ""))),
            view_id=str(raw.get("view_id", raw.get("viewId", ""))),
            bounds=Bounds.from_dict(raw.get("bounds")),
            clickable=bool(raw.get("clickable", False)),
            editable=bool(raw.get("editable", False)),
            scrollable=bool(raw.get("scrollable", False)),
            checkable=bool(raw.get("checkable", False)),
            checked=bool(raw.get("checked", False)),
            focused=bool(raw.get("focused", False)),
            is_password=bool(raw.get("is_password", raw.get("isPassword", False))),
            enabled=bool(raw.get("enabled", True)),
            redacted=bool(raw.get("redacted", False)),
        )

    def to_dict(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "class_name": self.class_name,
            "text": self.text,
            "content_desc": self.content_desc,
            "view_id": self.view_id,
            "bounds": self.bounds.to_dict(),
            "clickable": self.clickable,
            "editable": self.editable,
            "scrollable": self.scrollable,
            "checkable": self.checkable,
            "checked": self.checked,
            "focused": self.focused,
            "is_password": self.is_password,
            "enabled": self.enabled,
            "redacted": self.redacted,
        }

    def to_prompt_line(self) -> str:
        flags: list[str] = []
        if self.clickable:
            flags.append("click")
        if self.editable:
            flags.append("edit")
        if self.scrollable:
            flags.append("scroll")
        if self.checkable:
            flags.append("checked" if self.checked else "unchecked")
        if self.focused:
            flags.append("focused")
        if self.is_password or self.redacted:
            flags.append("SENSITIVE")
        if not self.enabled:
            flags.append("disabled")
        short_class = self.class_name.rsplit(".", 1)[-1] if self.class_name else "Node"
        parts = [f"#{self.id}", f"[{short_class}]"]
        if self.text:
            parts.append(f'text="{self.text}"')
        if self.content_desc and self.content_desc != self.text:
            parts.append(f'desc="{self.content_desc}"')
        if self.view_id:
            short_id = self.view_id.split("/")[-1]
            parts.append(f"id={short_id}")
        if flags:
            parts.append(f"({','.join(flags)})")
        b = self.bounds
        if b.width > 0 and b.height > 0:
            parts.append(f"@{b.left},{b.top}-{b.right},{b.bottom}")
        return " ".join(parts)


@dataclass
class UiSnapshot:
    package_name: str = ""
    activity_name: str = ""
    screen_width: int = 1080
    screen_height: int = 2400
    elements: list[UiElement] = field(default_factory=list)
    timestamp_ms: int = 0
    screenshot_b64: str | None = None

    def find_element(self, element_id: int) -> UiElement | None:
        for el in self.elements:
            if el.id == element_id:
                return el
        return None

    @classmethod
    def from_dict(cls, raw: dict[str, Any]) -> "UiSnapshot":
        raw_elements = raw.get("elements") or []
        elements = [
            UiElement.from_dict(item, fallback_id=i + 1)
            for i, item in enumerate(raw_elements)
            if isinstance(item, dict)
        ]
        return cls(
            package_name=str(raw.get("package_name", raw.get("packageName", ""))),
            activity_name=str(raw.get("activity_name", raw.get("activityName", ""))),
            screen_width=int(raw.get("screen_width", raw.get("screenWidth", 1080))),
            screen_height=int(raw.get("screen_height", raw.get("screenHeight", 2400))),
            elements=elements,
            timestamp_ms=int(raw.get("timestamp_ms", raw.get("timestampMs", 0))),
            screenshot_b64=raw.get("screenshot_b64", raw.get("screenshotB64")),
        )

    def to_dict(self) -> dict[str, Any]:
        data: dict[str, Any] = {
            "package_name": self.package_name,
            "activity_name": self.activity_name,
            "screen_width": self.screen_width,
            "screen_height": self.screen_height,
            "elements": [el.to_dict() for el in self.elements],
            "timestamp_ms": self.timestamp_ms,
        }
        if self.screenshot_b64:
            data["screenshot_b64"] = self.screenshot_b64
        return data

    def to_prompt_text(self, max_elements: int = 90) -> str:
        header = (
            f"APP: {self.package_name or 'unknown'}"
            f"{f' ({self.activity_name})' if self.activity_name else ''}\n"
            f"SCREEN: {self.screen_width}x{self.screen_height}\n"
            f"ELEMENTS ({min(len(self.elements), max_elements)}/{len(self.elements)}):"
        )
        lines = [header]
        for el in self.elements[:max_elements]:
            lines.append(el.to_prompt_line())
        return "\n".join(lines)


VALID_VERBS = frozenset(
    {
        "TAP",
        "LONG_PRESS",
        "TYPE",
        "SCROLL",
        "SWIPE",
        "LAUNCH",
        "OPEN",
        "BACK",
        "HOME",
        "RECENTS",
        "NOTIFICATIONS",
        "QUICK_SETTINGS",
        "SAY",
        "WAIT",
        "DONE",
        "ASK",
    }
)

VALID_DIRECTIONS = frozenset({"up", "down", "left", "right"})
_ID_RE = re.compile(r"^#(\d+)$")
_CODE_FENCE_RE = re.compile(r"^```")


@dataclass
class ActionCommand:
    verb: str
    target_id: int | None = None
    x: int | None = None
    y: int | None = None
    x2: int | None = None
    y2: int | None = None
    text: str | None = None
    direction: str | None = None
    duration_ms: int | None = None
    raw_line: str = ""

    def to_dsl(self) -> str:
        if self.verb in {"BACK", "HOME", "RECENTS", "NOTIFICATIONS", "QUICK_SETTINGS"}:
            return self.verb
        if self.verb in {"TAP", "LONG_PRESS"}:
            if self.target_id is not None:
                return f"{self.verb} #{self.target_id}"
            return f"{self.verb} {self.x or 0} {self.y or 0}"
        if self.verb == "TYPE":
            escaped = (self.text or "").replace("\\", "\\\\").replace('"', '\\"')
            if self.target_id is not None:
                return f'TYPE #{self.target_id} "{escaped}"'
            return f'TYPE "{escaped}"'
        if self.verb == "SCROLL":
            base = f"SCROLL {self.direction or 'down'}"
            if self.target_id is not None:
                return f"{base} #{self.target_id}"
            return base
        if self.verb == "SWIPE":
            return f"SWIPE {self.x or 0} {self.y or 0} {self.x2 or 0} {self.y2 or 0}"
        if self.verb in {"LAUNCH", "OPEN", "SAY", "DONE", "ASK"}:
            escaped = (self.text or "").replace("\\", "\\\\").replace('"', '\\"')
            return f'{self.verb} "{escaped}"'
        if self.verb == "WAIT":
            return f"WAIT {self.duration_ms or 500}"
        return self.raw_line

    def to_dict(self) -> dict[str, Any]:
        return {
            "verb": self.verb,
            "target_id": self.target_id,
            "x": self.x,
            "y": self.y,
            "x2": self.x2,
            "y2": self.y2,
            "text": self.text,
            "direction": self.direction,
            "duration_ms": self.duration_ms,
            "raw_line": self.raw_line or self.to_dsl(),
        }


def _parse_target_id(token: str) -> int | None:
    match = _ID_RE.match(token.strip())
    if not match:
        return None
    return int(match.group(1))


def _unquote_rest(text: str) -> str:
    stripped = text.strip()
    if len(stripped) >= 2 and stripped[0] == stripped[-1] and stripped[0] in {'"', "'"}:
        inner = stripped[1:-1]
        return inner.replace('\\"', '"').replace("\\'", "'").replace("\\\\", "\\")
    return stripped


def parse_action_line(line: str) -> ActionCommand | None:
    """Parse a single DSL line into an ``ActionCommand``, or ``None`` if non-action."""
    cleaned = line.strip()
    if not cleaned or cleaned.startswith("//") or _CODE_FENCE_RE.match(cleaned):
        return None
    # Strip optional leading list bullets or numbering emitted by some models
    cleaned = re.sub(r"^(?:[-*]|\d+\.)\s+", "", cleaned).strip()
    if not cleaned:
        return None

    parts = cleaned.split(None, 1)
    verb = parts[0].upper().rstrip(":")
    rest = parts[1].strip() if len(parts) > 1 else ""
    if verb not in VALID_VERBS:
        return None

    if verb in {"BACK", "HOME", "RECENTS", "NOTIFICATIONS", "QUICK_SETTINGS"}:
        return ActionCommand(verb=verb, raw_line=cleaned)

    if verb in {"TAP", "LONG_PRESS"}:
        if not rest:
            return None
        tid = _parse_target_id(rest.split()[0])
        if tid is not None:
            return ActionCommand(verb=verb, target_id=tid, raw_line=cleaned)
        coords = rest.replace(",", " ").split()
        if len(coords) >= 2:
            try:
                return ActionCommand(
                    verb=verb,
                    x=int(float(coords[0])),
                    y=int(float(coords[1])),
                    raw_line=cleaned,
                )
            except ValueError:
                return None
        return None

    if verb == "TYPE":
        if not rest:
            return None
        first_token = rest.split(None, 1)
        tid = _parse_target_id(first_token[0])
        if tid is not None:
            payload = _unquote_rest(first_token[1]) if len(first_token) > 1 else ""
            return ActionCommand(verb="TYPE", target_id=tid, text=payload, raw_line=cleaned)
        return ActionCommand(verb="TYPE", text=_unquote_rest(rest), raw_line=cleaned)

    if verb == "SCROLL":
        tokens = rest.split()
        direction = "down"
        tid = None
        for tok in tokens:
            low = tok.lower()
            if low in VALID_DIRECTIONS:
                direction = low
            else:
                parsed_id = _parse_target_id(tok)
                if parsed_id is not None:
                    tid = parsed_id
        return ActionCommand(verb="SCROLL", direction=direction, target_id=tid, raw_line=cleaned)

    if verb == "SWIPE":
        coords = rest.replace(",", " ").split()
        if len(coords) < 4:
            return None
        try:
            x1, y1, x2, y2 = (int(float(coords[i])) for i in range(4))
            duration = int(float(coords[4])) if len(coords) >= 5 else 300
            return ActionCommand(
                verb="SWIPE", x=x1, y=y1, x2=x2, y2=y2, duration_ms=duration, raw_line=cleaned
            )
        except ValueError:
            return None

    if verb in {"LAUNCH", "OPEN", "SAY", "DONE", "ASK"}:
        if not rest:
            return None
        try:
            tokens = shlex.split(rest)
            text = " ".join(tokens) if len(tokens) > 1 else tokens[0]
        except ValueError:
            text = _unquote_rest(rest)
        return ActionCommand(verb=verb, text=text, raw_line=cleaned)

    if verb == "WAIT":
        try:
            ms = int(float(rest)) if rest else 500
        except ValueError:
            ms = 500
        return ActionCommand(verb="WAIT", duration_ms=max(100, min(10_000, ms)), raw_line=cleaned)

    return None


def parse_action_block(text: str) -> list[ActionCommand]:
    """Parse all valid DSL lines from a model completion."""
    commands: list[ActionCommand] = []
    for line in text.splitlines():
        cmd = parse_action_line(line)
        if cmd is not None:
            commands.append(cmd)
    return commands
