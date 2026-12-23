"""Thin, zero-dependency HTTP provider adapters for Glide Brain.

Supports:
- ``demo``: offline deterministic planner for zero-key Dry Run testing
- ``openai`` / ``openrouter`` / ``deepseek`` / ``ollama`` / ``lmstudio`` / ``vllm``:
  OpenAI-compatible ``/chat/completions`` (with SSE line streaming)
- ``anthropic``: Claude ``/messages`` API
- ``gemini``: Google Gemini ``generateContent`` API
"""

from __future__ import annotations

import json
import re
import urllib.error
import urllib.request
from abc import ABC, abstractmethod
from typing import AsyncIterator

from .config import PROVIDER_PRESETS, BrainConfig
from .prompts import SYSTEM_PROMPT
from .protocol import UiSnapshot


class ProviderError(RuntimeError):
    """Raised when an LLM provider request fails."""


class BaseProvider(ABC):
    name: str
    model: str

    @abstractmethod
    def complete_sync(
        self,
        goal: str,
        snapshot: UiSnapshot,
        history: list[str],
    ) -> str:
        """Return raw DSL completion lines for one agent step."""

    async def stream_lines(
        self,
        goal: str,
        snapshot: UiSnapshot,
        history: list[str],
    ) -> AsyncIterator[str]:
        import asyncio

        text = await asyncio.to_thread(self.complete_sync, goal, snapshot, history)
        for line in text.splitlines():
            stripped = line.strip()
            if stripped:
                yield stripped


def _build_user_message(goal: str, snapshot: UiSnapshot, history: list[str]) -> str:
    hist_block = "\n".join(f"- {h}" for h in history[-8:]) if history else "(none yet)"
    return (
        f"USER GOAL: {goal}\n"
        f"PREVIOUS ACTIONS:\n{hist_block}\n\n"
        f"{snapshot.to_prompt_text()}"
    )


class DemoProvider(BaseProvider):
    """Offline heuristic planner so users can test Dry Run / Guide Mode with zero API keys."""

    name = "demo"
    model = "glide-dry-run-v1"

    _APP_SYNONYMS = {
        "settings": "Settings",
        "camera": "Camera",
        "chrome": "Chrome",
        "browser": "Chrome",
        "messages": "Messages",
        "sms": "Messages",
        "phone": "Phone",
        "dialer": "Phone",
        "clock": "Clock",
        "alarm": "Clock",
        "youtube": "YouTube",
        "maps": "Maps",
        "calculator": "Calculator",
        "calendar": "Calendar",
        "spotify": "Spotify",
        "whatsapp": "WhatsApp",
    }

    def complete_sync(
        self,
        goal: str,
        snapshot: UiSnapshot,
        history: list[str],
    ) -> str:
        g = goal.strip().lower()
        if any(word in g for word in ("go home", "home screen")):
            return 'SAY "Going home"\nHOME\nDONE "Returned to the home screen"'
        if "go back" in g or g == "back":
            return 'SAY "Going back"\nBACK\nDONE "Navigated back"'
        if "notification" in g:
            return 'SAY "Opening notifications"\nNOTIFICATIONS\nDONE "Opened notifications shade"'
        if "quick settings" in g:
            return 'SAY "Opening quick settings"\nQUICK_SETTINGS\nDONE "Opened quick settings"'
        if "recents" in g or "switch app" in g:
            return 'SAY "Showing recent apps"\nRECENTS\nDONE "Opened recent apps"'
        if "scroll up" in g:
            return 'SAY "Scrolling up"\nSCROLL up\nDONE "Scrolled up"'
        if "scroll down" in g or "scroll" in g:
            return 'SAY "Scrolling down"\nSCROLL down\nDONE "Scrolled down"'

        # Try matching "open <app>"
        open_match = re.search(r"\b(?:open|launch|start)\s+([a-z0-9 ]+)", g)
        if open_match:
            requested = open_match.group(1).strip()
            for key, display in self._APP_SYNONYMS.items():
                if key in requested:
                    return f'SAY "Opening {display}"\nOPEN "{display}"\nDONE "Dry-run preview: open {display}"'

        # Try matching "type <text>" into an editable field
        type_match = re.search(r'\b(?:type|enter|search(?: for)?)\s+"?([^"]+)"?', goal, re.IGNORECASE)
        if type_match:
            query = type_match.group(1).strip()
            for el in snapshot.elements:
                if el.editable and not el.is_password and not el.redacted:
                    return (
                        f'SAY "Typing {query}"\n'
                        f'TYPE #{el.id} "{query}"\n'
                        f'DONE "Dry-run preview: typed into #{el.id}"'
                    )

        # Try matching element label overlap
        tokens = {t for t in re.findall(r"[a-z0-9]+", g) if len(t) >= 2}
        tokens -= {"the", "and", "for", "tap", "click", "press", "please", "can", "you", "this", "to", "on", "in", "it", "my"}
        best_el = None
        best_score = 0
        for el in snapshot.elements:
            if el.is_password or el.redacted:
                continue
            label_tokens = set(re.findall(r"[a-z0-9]+", el.label().lower()))
            score = len(tokens & label_tokens)
            if el.clickable:
                score += 1 if score > 0 else 0
            if score > best_score:
                best_score = score
                best_el = el
        if best_el is not None:
            return (
                f'SAY "Targeting {best_el.label()[:24]}"\n'
                f"TAP #{best_el.id}\n"
                f'DONE "Dry-run preview: would tap #{best_el.id} ({best_el.label()[:32]})"'
            )

        return (
            'SAY "I could not find a matching control on this screen"\n'
            'ASK "Which button or app should I interact with?"'
        )


class OpenAICompatProvider(BaseProvider):
    """Adapter for OpenAI, OpenRouter, DeepSeek, Ollama, LM Studio, and vLLM."""

    def __init__(self, name: str, model: str, base_url: str, api_key: str, timeout_s: float = 30.0):
        self.name = name
        self.model = model
        self.base_url = base_url.rstrip("/")
        self.api_key = api_key
        self.timeout_s = timeout_s

    def complete_sync(self, goal: str, snapshot: UiSnapshot, history: list[str]) -> str:
        url = f"{self.base_url}/chat/completions"
        payload: dict[str, object] = {
            "model": self.model,
            "temperature": 0.0,
            "max_tokens": 128,
            "messages": [
                {"role": "system", "content": SYSTEM_PROMPT},
                {"role": "user", "content": _build_user_message(goal, snapshot, history)},
            ],
        }
        if self.name == "ollama":
            # Keep the model warm in Apple Silicon unified memory for near-zero latency.
            payload["keep_alive"] = "30m"
            payload["options"] = {"num_ctx": 2048, "num_predict": 128}
        headers = {"Content-Type": "application/json"}
        if self.api_key:
            headers["Authorization"] = f"Bearer {self.api_key}"
        req = urllib.request.Request(
            url,
            data=json.dumps(payload).encode("utf-8"),
            headers=headers,
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=self.timeout_s) as resp:
                data = json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as exc:
            body = exc.read().decode("utf-8", errors="replace")[:400]
            raise ProviderError(f"{self.name} HTTP {exc.code}: {body}") from exc
        except Exception as exc:
            raise ProviderError(f"{self.name} request failed: {exc}") from exc

        choices = data.get("choices") or []
        if not choices:
            raise ProviderError(f"{self.name} returned no choices.")
        return str(choices[0].get("message", {}).get("content", "")).strip()


class AnthropicProvider(BaseProvider):
    """Thin adapter for Anthropic Claude Messages API."""

    def __init__(self, model: str, base_url: str, api_key: str, timeout_s: float = 30.0):
        self.name = "anthropic"
        self.model = model
        self.base_url = base_url.rstrip("/")
        self.api_key = api_key
        self.timeout_s = timeout_s

    def complete_sync(self, goal: str, snapshot: UiSnapshot, history: list[str]) -> str:
        if not self.api_key:
            raise ProviderError("ANTHROPIC_API_KEY is required for the anthropic provider.")
        url = f"{self.base_url}/messages"
        payload = {
            "model": self.model,
            "max_tokens": 256,
            "temperature": 0.1,
            "system": SYSTEM_PROMPT,
            "messages": [
                {"role": "user", "content": _build_user_message(goal, snapshot, history)},
            ],
        }
        headers = {
            "Content-Type": "application/json",
            "x-api-key": self.api_key,
            "anthropic-version": "2023-06-01",
        }
        req = urllib.request.Request(
            url,
            data=json.dumps(payload).encode("utf-8"),
            headers=headers,
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=self.timeout_s) as resp:
                data = json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as exc:
            body = exc.read().decode("utf-8", errors="replace")[:400]
            raise ProviderError(f"anthropic HTTP {exc.code}: {body}") from exc
        except Exception as exc:
            raise ProviderError(f"anthropic request failed: {exc}") from exc

        blocks = data.get("content") or []
        texts = [b.get("text", "") for b in blocks if b.get("type") == "text"]
        return "\n".join(texts).strip()


class GeminiProvider(BaseProvider):
    """Thin adapter for Google Gemini generateContent API (supports optional masked screenshot + 503 failover)."""

    FALLBACK_MODELS = ("gemini-helium", "gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemini-4-hydrogen")

    def __init__(self, model: str, base_url: str, api_key: str, timeout_s: float = 30.0):
        self.name = "gemini"
        self.model = model
        self.base_url = base_url.rstrip("/")
        self.api_key = api_key
        self.timeout_s = timeout_s

    def complete_sync(self, goal: str, snapshot: UiSnapshot, history: list[str]) -> str:
        if not self.api_key:
            raise ProviderError("GEMINI_API_KEY is required for the gemini provider.")
        parts: list[dict[str, object]] = [
            {"text": _build_user_message(goal, snapshot, history)}
        ]
        if snapshot.screenshot_b64:
            parts.append(
                {
                    "inline_data": {
                        "mime_type": "image/jpeg",
                        "data": snapshot.screenshot_b64,
                    }
                }
            )
        payload = json.dumps(
            {
                "system_instruction": {"parts": [{"text": SYSTEM_PROMPT}]},
                "contents": [{"role": "user", "parts": parts}],
                "generationConfig": {"temperature": 0.1, "maxOutputTokens": 256},
            }
        ).encode("utf-8")

        chain = list(dict.fromkeys([self.model, *self.FALLBACK_MODELS]))
        last_err = "gemini request failed"
        for candidate in chain:
            url = f"{self.base_url}/models/{candidate}:generateContent?key={self.api_key}"
            req = urllib.request.Request(
                url,
                data=payload,
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            try:
                with urllib.request.urlopen(req, timeout=self.timeout_s) as resp:
                    data = json.loads(resp.read().decode("utf-8"))
                candidates = data.get("candidates") or []
                if not candidates:
                    last_err = f"gemini ({candidate}) returned no candidates."
                    continue
                out_parts = candidates[0].get("content", {}).get("parts") or []
                return "\n".join(str(p.get("text", "")) for p in out_parts).strip()
            except urllib.error.HTTPError as exc:
                body = exc.read().decode("utf-8", errors="replace")[:300]
                last_err = f"gemini ({candidate}) HTTP {exc.code}: {body}"
                if exc.code in {429, 500, 503, 404}:
                    continue
                raise ProviderError(last_err) from exc
            except Exception as exc:
                last_err = f"gemini ({candidate}) request failed: {exc}"
                continue
        raise ProviderError(last_err)


def build_provider(config: BrainConfig) -> BaseProvider:
    name = config.provider_name
    preset = PROVIDER_PRESETS.get(name)
    if name == "demo" or preset is None:
        return DemoProvider()
    kind = preset["kind"]
    base_url = config.resolved_base_url()
    api_key = config.resolved_api_key()
    model = config.model_name
    if kind == "openai_compat":
        return OpenAICompatProvider(name, model, base_url, api_key, config.request_timeout_s)
    if kind == "anthropic":
        return AnthropicProvider(model, base_url, api_key, config.request_timeout_s)
    if kind == "gemini":
        return GeminiProvider(model, base_url, api_key, config.request_timeout_s)
    return DemoProvider()
