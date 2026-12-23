"""Deterministic safety gatekeeper for Android actions.

Mirrors ``SafetyGatekeeper.kt`` on Android so risk policy is identical whether
running standalone on-device or routed through the companion Brain server.
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from enum import Enum

from .protocol import ActionCommand, UiSnapshot


class RiskLevel(str, Enum):
    SAFE = "SAFE"
    CAUTION = "CAUTION"
    CONFIRM_REQUIRED = "CONFIRM_REQUIRED"
    BLOCKED = "BLOCKED"


@dataclass
class SafetyDecision:
    level: RiskLevel
    reason: str
    target_label: str = ""

    @property
    def needs_confirmation(self) -> bool:
        return self.level == RiskLevel.CONFIRM_REQUIRED

    @property
    def is_blocked(self) -> bool:
        return self.level == RiskLevel.BLOCKED

    def to_dict(self) -> dict[str, str]:
        return {
            "level": self.level.value,
            "reason": self.reason,
            "target_label": self.target_label,
        }


_CONFIRM_KEYWORDS = re.compile(
    r"\b("
    r"pay|pay\s+now|purchase|buy\s+now|place\s+order|checkout|confirm\s+order|"
    r"send|send\s+money|transfer|wire|upi|venmo|paypal|"
    r"delete|remove\s+account|erase|wipe|factory\s+reset|reset\s+phone|"
    r"uninstall|clear\s+data|format|deactivate|"
    r"post|publish|tweet|submit|book\s+now|confirm\s+booking|approve|authorize"
    r")\b",
    re.IGNORECASE,
)

_BLOCKED_PACKAGES = re.compile(
    r"(com\.android\.settings\.password|biometricprompt|keyguard|com\.android\.packageinstaller)",
    re.IGNORECASE,
)

_SENSITIVE_PACKAGES = re.compile(
    r"(bank|wallet|paypal|venmo|gpay|paytm|phonepe|stripe|coinbase|robinhood|authenticator|1password|bitwarden|lastpass)",
    re.IGNORECASE,
)

_BLOCKED_TEXT = re.compile(
    r"\b(factory\s+reset|erase\s+all\s+data|disable\s+play\s+protect|install\s+unknown\s+apps)\b",
    re.IGNORECASE,
)


def classify_action(
    command: ActionCommand,
    snapshot: UiSnapshot | None = None,
    strict: bool = True,
) -> SafetyDecision:
    """Classify an ``ActionCommand`` into SAFE / CAUTION / CONFIRM_REQUIRED / BLOCKED."""
    verb = command.verb.upper()
    if verb in {"SAY", "DONE", "ASK", "WAIT"}:
        return SafetyDecision(RiskLevel.SAFE, "Non-mutating communication or wait action.")

    if verb in {"BACK", "HOME", "RECENTS", "NOTIFICATIONS", "QUICK_SETTINGS", "SCROLL", "SWIPE"}:
        return SafetyDecision(RiskLevel.SAFE, f"Navigation action ({verb}).")

    if verb in {"LAUNCH", "OPEN"}:
        pkg = (command.text or "").lower()
        if _SENSITIVE_PACKAGES.search(pkg):
            return SafetyDecision(
                RiskLevel.CAUTION,
                f"Opening sensitive app ({command.text}).",
                target_label=command.text or "",
            )
        return SafetyDecision(RiskLevel.SAFE, f"Opening app ({command.text}).", target_label=command.text or "")

    target_el = (
        snapshot.find_element(command.target_id)
        if snapshot is not None and command.target_id is not None
        else None
    )
    target_label = target_el.label() if target_el else (command.text or "")
    package_name = snapshot.package_name if snapshot else ""

    if target_el is not None and (target_el.is_password or target_el.redacted):
        return SafetyDecision(
            RiskLevel.BLOCKED,
            "Blocked interaction with a password or sensitive redacted field.",
            target_label=target_label,
        )

    if package_name and _BLOCKED_PACKAGES.search(package_name):
        return SafetyDecision(
            RiskLevel.BLOCKED,
            f"Blocked automated action inside security-critical screen ({package_name}).",
            target_label=target_label,
        )

    combined_text = f"{target_label} {command.text or ''} {target_el.view_id if target_el else ''}"
    if _BLOCKED_TEXT.search(combined_text):
        return SafetyDecision(
            RiskLevel.BLOCKED,
            "Blocked destructive system security action.",
            target_label=target_label,
        )

    if verb in {"TAP", "LONG_PRESS"} and _CONFIRM_KEYWORDS.search(combined_text):
        return SafetyDecision(
            RiskLevel.CONFIRM_REQUIRED,
            f"Action matches high-impact trigger: '{target_label}'.",
            target_label=target_label,
        )

    if strict and package_name and _SENSITIVE_PACKAGES.search(package_name) and verb in {"TAP", "LONG_PRESS", "TYPE"}:
        return SafetyDecision(
            RiskLevel.CONFIRM_REQUIRED,
            f"Action inside sensitive app ({package_name}) requires confirmation.",
            target_label=target_label,
        )

    if verb == "TYPE" and target_el is not None and target_el.editable:
        return SafetyDecision(
            RiskLevel.CAUTION,
            f"Typing into editable field '{target_label}'.",
            target_label=target_label,
        )

    return SafetyDecision(RiskLevel.SAFE, f"Standard UI action ({verb}).", target_label=target_label)
