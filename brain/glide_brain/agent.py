"""Glide Brain planning & streaming line-by-line decision loop."""

from __future__ import annotations

import statistics
import time
from dataclasses import dataclass, field
from typing import Any

from .config import BrainConfig
from .gatekeeper import SafetyDecision, classify_action
from .protocol import ActionCommand, UiSnapshot, parse_action_line
from .providers import BaseProvider, build_provider
from .redactor import redact_snapshot


@dataclass
class PlannedAction:
    command: ActionCommand
    safety: SafetyDecision
    latency_ms: float

    def to_dict(self) -> dict[str, Any]:
        return {
            "command": self.command.to_dict(),
            "dsl": self.command.to_dsl(),
            "safety": self.safety.to_dict(),
            "latency_ms": round(self.latency_ms, 2),
        }


@dataclass
class StepResult:
    goal: str
    mode: str
    provider: str
    model: str
    actions: list[PlannedAction] = field(default_factory=list)
    masked_fields: int = 0
    total_latency_ms: float = 0.0
    raw_lines: list[str] = field(default_factory=list)

    def to_dict(self) -> dict[str, Any]:
        return {
            "goal": self.goal,
            "mode": self.mode,
            "provider": self.provider,
            "model": self.model,
            "masked_fields": self.masked_fields,
            "total_latency_ms": round(self.total_latency_ms, 2),
            "actions": [a.to_dict() for a in self.actions],
            "raw_lines": self.raw_lines,
        }


class GlideAgent:
    """Coordinates redaction, provider invocation, line parsing, and safety gating."""

    def __init__(self, config: BrainConfig, provider: BaseProvider | None = None):
        self.config = config
        self.provider = provider or build_provider(config)
        self.latency_samples_ms: list[float] = []

    def p50_latency_ms(self) -> float:
        if not self.latency_samples_ms:
            return 0.0
        return round(statistics.median(self.latency_samples_ms[-100:]), 2)

    async def plan_step(
        self,
        goal: str,
        snapshot: UiSnapshot,
        history: list[str] | None = None,
        mode: str = "act",
    ) -> StepResult:
        t0 = time.perf_counter()
        masked_count = 0
        effective_snapshot = snapshot
        if self.config.redact_sensitive:
            effective_snapshot, masked_count = redact_snapshot(snapshot)

        result = StepResult(
            goal=goal,
            mode=mode,
            provider=self.provider.name,
            model=self.provider.model,
            masked_fields=masked_count,
        )

        hist = history or []
        action_count = 0
        async for line in self.provider.stream_lines(goal, effective_snapshot, hist):
            result.raw_lines.append(line)
            cmd = parse_action_line(line)
            if cmd is None:
                continue
            # Cap mutating actions per turn to prevent small-model tap storms (#2..#14).
            if cmd.verb not in {"SAY", "DONE", "ASK", "WAIT"}:
                action_count += 1
                if action_count > 3:
                    continue
            safety = classify_action(
                cmd,
                effective_snapshot,
                strict=self.config.strict_safety,
            )
            step_ms = (time.perf_counter() - t0) * 1000.0
            result.actions.append(PlannedAction(command=cmd, safety=safety, latency_ms=step_ms))
            self.latency_samples_ms.append(step_ms)

        result.total_latency_ms = (time.perf_counter() - t0) * 1000.0
        return result
