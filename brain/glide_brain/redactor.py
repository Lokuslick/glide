"""Privacy-first sensitive field & secret redaction.

Mirrors ``SecureFieldMask.kt`` on Android: masks password inputs, OTP codes,
card numbers, and API tokens before UI context leaves the local boundary.
"""

from __future__ import annotations

import copy
import re

from .protocol import UiElement, UiSnapshot

_SENSITIVE_HINTS = re.compile(
    r"\b("
    r"password|passcode|passwd|pin\s*code|secret|cvv|cvc|security\s*code|"
    r"card\s*number|credit\s*card|debit\s*card|routing\s*number|iban|"
    r"ssn|social\s*security|one[- ]time|otp|2fa|verification\s*code|"
    r"api[- ]?key|private\s*key|seed\s*phrase|recovery\s*phrase"
    r")\b",
    re.IGNORECASE,
)

_CREDIT_CARD_RE = re.compile(r"\b(?:\d[ -]*?){13,19}\b")
_API_KEY_RE = re.compile(
    r"\b(?:sk-[A-Za-z0-9_-]{16,}|AIza[0-9A-Za-z_-]{20,}|ghp_[A-Za-z0-9]{20,}|xoxb-[A-Za-z0-9-]+)\b"
)
_OTP_INLINE_RE = re.compile(
    r"((?:code|otp|pin|passcode)\s*(?:is|:)\s*)(\d{4,8})", re.IGNORECASE
)


def redact_text(text: str) -> tuple[str, bool]:
    """Redact inline secrets such as card numbers, API keys, and OTP values."""
    if not text:
        return text, False
    changed = False
    out = text

    def _sub_card(_match: re.Match[str]) -> str:
        nonlocal changed
        changed = True
        return "[REDACTED_CARD]"

    def _sub_key(_match: re.Match[str]) -> str:
        nonlocal changed
        changed = True
        return "[REDACTED_KEY]"

    def _sub_otp(match: re.Match[str]) -> str:
        nonlocal changed
        changed = True
        return f"{match.group(1)}[REDACTED_OTP]"

    out = _API_KEY_RE.sub(_sub_key, out)
    out = _CREDIT_CARD_RE.sub(_sub_card, out)
    out = _OTP_INLINE_RE.sub(_sub_otp, out)
    return out, changed


def is_sensitive_element(el: UiElement) -> bool:
    if el.is_password or el.redacted:
        return True
    meta = f"{el.view_id} {el.content_desc}"
    if _SENSITIVE_HINTS.search(meta) and el.editable:
        return True
    if _SENSITIVE_HINTS.search(el.text) and el.editable:
        return True
    return False


def redact_snapshot(snapshot: UiSnapshot) -> tuple[UiSnapshot, int]:
    """Return a redacted copy of ``snapshot`` and count of masked elements."""
    clean = copy.deepcopy(snapshot)
    masked_count = 0
    for el in clean.elements:
        if is_sensitive_element(el):
            el.text = "[REDACTED]"
            el.redacted = True
            masked_count += 1
            continue
        new_text, t_changed = redact_text(el.text)
        new_desc, d_changed = redact_text(el.content_desc)
        if t_changed or d_changed:
            el.text = new_text
            el.content_desc = new_desc
            el.redacted = True
            masked_count += 1
    return clean, masked_count
