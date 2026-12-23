"""Configuration for Glide Brain loaded from environment variables or CLI flags."""

from __future__ import annotations

import os
from dataclasses import dataclass, field


PROVIDER_PRESETS: dict[str, dict[str, str]] = {
    "demo": {
        "kind": "demo",
        "base_url": "",
        "default_model": "glide-dry-run-v1",
        "api_key_env": "",
    },
    "gemini": {
        "kind": "gemini",
        "base_url": "https://generativelanguage.googleapis.com/v1beta",
        "default_model": "gemini-2.5-flash",
        "api_key_env": "GEMINI_API_KEY",
    },
    "openai": {
        "kind": "openai_compat",
        "base_url": "https://api.openai.com/v1",
        "default_model": "gpt-4.1-mini",
        "api_key_env": "OPENAI_API_KEY",
    },
    "anthropic": {
        "kind": "anthropic",
        "base_url": "https://api.anthropic.com/v1",
        "default_model": "claude-sonnet-4-20250514",
        "api_key_env": "ANTHROPIC_API_KEY",
    },
    "openrouter": {
        "kind": "openai_compat",
        "base_url": "https://openrouter.ai/api/v1",
        "default_model": "google/gemini-2.5-flash",
        "api_key_env": "OPENROUTER_API_KEY",
    },
    "deepseek": {
        "kind": "openai_compat",
        "base_url": "https://api.deepseek.com/v1",
        "default_model": "deepseek-chat",
        "api_key_env": "DEEPSEEK_API_KEY",
    },
    "ollama": {
        "kind": "openai_compat",
        "base_url": "http://127.0.0.1:11434/v1",
        "default_model": "qwen2.5:7b",
        "api_key_env": "",
    },
    "lmstudio": {
        "kind": "openai_compat",
        "base_url": "http://127.0.0.1:1234/v1",
        "default_model": "local-model",
        "api_key_env": "",
    },
    "vllm": {
        "kind": "openai_compat",
        "base_url": "http://127.0.0.1:8000/v1",
        "default_model": "default",
        "api_key_env": "VLLM_API_KEY",
    },
}


def parse_model_spec(spec: str) -> tuple[str, str]:
    """Parse ``provider:model`` strings like ``ollama:qwen2.5:7b``."""
    raw = (spec or "demo").strip()
    if ":" not in raw:
        name = raw.lower()
        preset = PROVIDER_PRESETS.get(name, PROVIDER_PRESETS["demo"])
        return name if name in PROVIDER_PRESETS else "demo", preset["default_model"]
    provider, model = raw.split(":", 1)
    provider = provider.strip().lower()
    model = model.strip()
    if not model and provider in PROVIDER_PRESETS:
        model = PROVIDER_PRESETS[provider]["default_model"]
    return provider, model


@dataclass
class BrainConfig:
    host: str = "127.0.0.1"
    port: int = 8765
    model_spec: str = "demo"
    base_url: str = ""
    api_key: str = ""
    strict_safety: bool = True
    redact_sensitive: bool = True
    max_steps: int = 12
    request_timeout_s: float = 30.0
    allow_remote: bool = False
    extra_headers: dict[str, str] = field(default_factory=dict)

    @property
    def provider_name(self) -> str:
        provider, _ = parse_model_spec(self.model_spec)
        return provider

    @property
    def model_name(self) -> str:
        _, model = parse_model_spec(self.model_spec)
        return model

    def resolved_base_url(self) -> str:
        if self.base_url:
            return self.base_url.rstrip("/")
        preset = PROVIDER_PRESETS.get(self.provider_name, {})
        return preset.get("base_url", "").rstrip("/")

    def resolved_api_key(self) -> str:
        if self.api_key:
            return self.api_key
        preset = PROVIDER_PRESETS.get(self.provider_name, {})
        env_name = preset.get("api_key_env", "")
        return os.environ.get(env_name, "") if env_name else ""

    @classmethod
    def from_env(cls) -> "BrainConfig":
        model_spec = os.environ.get("GLIDE_MODEL", "")
        if not model_spec:
            if os.environ.get("GEMINI_API_KEY"):
                model_spec = "gemini:gemini-2.5-flash"
            elif os.environ.get("OPENAI_API_KEY"):
                model_spec = "openai:gpt-4.1-mini"
            elif os.environ.get("ANTHROPIC_API_KEY"):
                model_spec = "anthropic:claude-sonnet-4-20250514"
            elif os.environ.get("OPENROUTER_API_KEY"):
                model_spec = "openrouter:google/gemini-2.5-flash"
            elif os.environ.get("DEEPSEEK_API_KEY"):
                model_spec = "deepseek:deepseek-chat"
            else:
                model_spec = "demo"
        return cls(
            host=os.environ.get("GLIDE_HOST", "127.0.0.1"),
            port=int(os.environ.get("GLIDE_PORT", "8765")),
            model_spec=model_spec,
            base_url=os.environ.get("GLIDE_BASE_URL", ""),
            api_key=os.environ.get("GLIDE_API_KEY", ""),
            strict_safety=os.environ.get("GLIDE_STRICT_SAFETY", "1") != "0",
            redact_sensitive=os.environ.get("GLIDE_REDACT_SENSITIVE", "1") != "0",
            max_steps=int(os.environ.get("GLIDE_MAX_STEPS", "12")),
            request_timeout_s=float(os.environ.get("GLIDE_TIMEOUT_S", "30")),
            allow_remote=os.environ.get("GLIDE_ALLOW_REMOTE", "0") == "1",
        )
