"""Minimal stdio JSON-RPC MCP server for Glide.

Exposes Android screen observation & safety-gated actions to MCP clients
(Cursor, Claude Code, Antigravity, etc.).
"""

from __future__ import annotations

import json
import sys
from typing import Any

from .adb_bridge import AdbBridge
from .config import BrainConfig
from .gatekeeper import classify_action
from .protocol import parse_action_line
from .redactor import redact_snapshot

TOOLS = [
    {
        "name": "android_observe",
        "description": "Capture the redacted indexed UI tree (#1, #2, ...) from the connected Android device.",
        "inputSchema": {"type": "object", "properties": {}},
    },
    {
        "name": "android_act",
        "description": "Execute a single Glide DSL command (e.g. 'TAP #3', 'SCROLL down', 'BACK') with safety gating.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "command": {"type": "string", "description": "Glide Action DSL line"},
                "dry_run": {"type": "boolean", "default": False},
            },
            "required": ["command"],
        },
    },
    {
        "name": "android_status",
        "description": "Return Glide Brain provider, model, and safety policy status.",
        "inputSchema": {"type": "object", "properties": {}},
    },
]


def handle_mcp_request(
    req: dict[str, Any],
    config: BrainConfig,
    bridge: AdbBridge | None = None,
) -> dict[str, Any] | None:
    req_id = req.get("id")
    method = req.get("method", "")
    params = req.get("params") or {}

    if method == "notifications/initialized":
        return None
    if method == "initialize":
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {
                "protocolVersion": "2024-11-05",
                "serverInfo": {"name": "glide-brain", "version": "0.1.0"},
                "capabilities": {"tools": {}},
            },
        }
    if method == "tools/list":
        return {"jsonrpc": "2.0", "id": req_id, "result": {"tools": TOOLS}}
    if method == "tools/call":
        name = params.get("name", "")
        args = params.get("arguments") or {}
        if name == "android_status":
            text = json.dumps(
                {
                    "provider": config.provider_name,
                    "model": config.model_name,
                    "strict_safety": config.strict_safety,
                    "redact_sensitive": config.redact_sensitive,
                },
                indent=2,
            )
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {"content": [{"type": "text", "text": text}]},
            }
        adb = bridge or AdbBridge()
        if name == "android_observe":
            try:
                snap = adb.observe()
                clean, masked = redact_snapshot(snap)
                body = f"(masked_fields={masked})\n{clean.to_prompt_text()}"
                return {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {"content": [{"type": "text", "text": body}]},
                }
            except Exception as exc:
                return {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "isError": True,
                        "content": [{"type": "text", "text": f"ADB observe failed: {exc}"}],
                    },
                }
        if name == "android_act":
            cmd_text = str(args.get("command", ""))
            dry_run = bool(args.get("dry_run", False))
            cmd = parse_action_line(cmd_text)
            if cmd is None:
                return {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "isError": True,
                        "content": [{"type": "text", "text": f"Invalid Glide DSL command: {cmd_text}"}],
                    },
                }
            snap = adb.observe() if not dry_run else None
            clean = redact_snapshot(snap)[0] if snap is not None else None
            decision = classify_action(cmd, clean, strict=config.strict_safety)
            if decision.is_blocked or decision.needs_confirmation:
                return {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "isError": True,
                        "content": [
                            {
                                "type": "text",
                                "text": json.dumps(
                                    {"status": "gated", "dsl": cmd.to_dsl(), "safety": decision.to_dict()}
                                ),
                            }
                        ],
                    },
                }
            if dry_run:
                return {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "content": [
                            {
                                "type": "text",
                                "text": json.dumps(
                                    {"status": "dry_run", "dsl": cmd.to_dsl(), "safety": decision.to_dict()}
                                ),
                            }
                        ]
                    },
                }
            outcome = adb.execute(cmd, clean or snap)  # type: ignore[arg-type]
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {
                    "content": [
                        {
                            "type": "text",
                            "text": json.dumps(
                                {"status": "ok", "dsl": cmd.to_dsl(), "outcome": outcome}
                            ),
                        }
                    ]
                },
            }

    return {
        "jsonrpc": "2.0",
        "id": req_id,
        "error": {"code": -32601, "message": f"Method not found: {method}"},
    }


def run_mcp_stdio(config: BrainConfig) -> None:
    bridge = AdbBridge()
    for line in sys.stdin:
        raw = line.strip()
        if not raw:
            continue
        try:
            req = json.loads(raw)
        except json.JSONDecodeError:
            continue
        resp = handle_mcp_request(req, config, bridge=bridge)
        if resp is not None:
            sys.stdout.write(json.dumps(resp) + "\n")
            sys.stdout.flush()
