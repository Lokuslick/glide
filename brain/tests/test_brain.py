"""Unit tests for Glide Brain (zero external test dependencies required)."""

from __future__ import annotations

import asyncio
import json
import unittest

from glide_brain.adb_bridge import parse_uiautomator_xml
from glide_brain.agent import GlideAgent
from glide_brain.config import BrainConfig, parse_model_spec
from glide_brain.gatekeeper import RiskLevel, classify_action
from glide_brain.mcp_server import handle_mcp_request
from glide_brain.protocol import Bounds, UiElement, UiSnapshot, parse_action_block, parse_action_line
from glide_brain.redactor import redact_snapshot, redact_text
from glide_brain.ws_server import GlideBrainServer, encode_ws_frame


class ProtocolTests(unittest.TestCase):
    def test_parse_target_commands(self) -> None:
        cmd = parse_action_line("TAP #7")
        assert cmd is not None
        self.assertEqual(cmd.verb, "TAP")
        self.assertEqual(cmd.target_id, 7)
        self.assertEqual(cmd.to_dsl(), "TAP #7")

        typed = parse_action_line('TYPE #3 "hello world"')
        assert typed is not None
        self.assertEqual(typed.verb, "TYPE")
        self.assertEqual(typed.target_id, 3)
        self.assertEqual(typed.text, "hello world")

        scrolled = parse_action_line("SCROLL up #2")
        assert scrolled is not None
        self.assertEqual(scrolled.direction, "up")
        self.assertEqual(scrolled.target_id, 2)

    def test_parse_block_ignores_prose_and_fences(self) -> None:
        raw = "```dsl\n// comment\n1. SAY \"Opening\"\n- TAP #2\nnot a command\nDONE \"Finished\"\n```"
        cmds = parse_action_block(raw)
        self.assertEqual([c.verb for c in cmds], ["SAY", "TAP", "DONE"])

    def test_parse_model_spec(self) -> None:
        self.assertEqual(parse_model_spec("ollama:qwen2.5:7b"), ("ollama", "qwen2.5:7b"))
        self.assertEqual(parse_model_spec("demo"), ("demo", "glide-dry-run-v1"))


class RedactorTests(unittest.TestCase):
    def test_redact_password_and_inline_secrets(self) -> None:
        snap = UiSnapshot(
            package_name="com.example.login",
            elements=[
                UiElement(1, "EditText", "hunter2", is_password=True, editable=True),
                UiElement(2, "TextView", "Your OTP code is 482910"),
                UiElement(3, "TextView", "Token sk-1234567890abcdefghijklmnop"),
                UiElement(4, "Button", "Sign in", clickable=True),
            ],
        )
        clean, count = redact_snapshot(snap)
        self.assertEqual(count, 3)
        self.assertEqual(clean.elements[0].text, "[REDACTED]")
        self.assertIn("[REDACTED_OTP]", clean.elements[1].text)
        self.assertIn("[REDACTED_KEY]", clean.elements[2].text)
        self.assertEqual(clean.elements[3].text, "Sign in")

    def test_redact_card(self) -> None:
        out, changed = redact_text("Card 4532 1234 5678 9010")
        self.assertTrue(changed)
        self.assertEqual(out, "Card [REDACTED_CARD]")


class GatekeeperTests(unittest.TestCase):
    def test_risk_levels(self) -> None:
        snap = UiSnapshot(
            package_name="com.example.shop",
            elements=[
                UiElement(1, "Button", "Pay now", clickable=True),
                UiElement(2, "EditText", "[REDACTED]", is_password=True, redacted=True),
                UiElement(3, "Button", "Browse catalog", clickable=True),
                UiElement(4, "Button", "Factory reset", clickable=True),
            ],
        )
        self.assertEqual(classify_action(parse_action_line("TAP #1"), snap).level, RiskLevel.CONFIRM_REQUIRED)  # type: ignore[arg-type]
        self.assertEqual(classify_action(parse_action_line("TAP #2"), snap).level, RiskLevel.BLOCKED)  # type: ignore[arg-type]
        self.assertEqual(classify_action(parse_action_line("TAP #3"), snap).level, RiskLevel.SAFE)  # type: ignore[arg-type]
        self.assertEqual(classify_action(parse_action_line("TAP #4"), snap).level, RiskLevel.BLOCKED)  # type: ignore[arg-type]

    def test_sensitive_package_confirmation(self) -> None:
        snap = UiSnapshot(
            package_name="com.google.android.apps.walletnfcrel",
            elements=[UiElement(1, "Button", "Continue", clickable=True)],
        )
        dec = classify_action(parse_action_line("TAP #1"), snap, strict=True)  # type: ignore[arg-type]
        self.assertEqual(dec.level, RiskLevel.CONFIRM_REQUIRED)


class AgentAndBridgeTests(unittest.TestCase):
    def test_demo_agent_dry_run(self) -> None:
        snap = UiSnapshot(
            package_name="com.android.settings",
            elements=[
                UiElement(1, "TextView", "Wi-Fi", clickable=True, bounds=Bounds(0, 100, 500, 200)),
                UiElement(2, "EditText", "secret", is_password=True, editable=True),
            ],
        )
        agent = GlideAgent(BrainConfig(model_spec="demo"))
        step = asyncio.run(agent.plan_step("Tap Wi-Fi", snap, mode="dry_run"))
        self.assertEqual(step.masked_fields, 1)
        verbs = [a.command.verb for a in step.actions]
        self.assertIn("TAP", verbs)
        self.assertIn("DONE", verbs)

    def test_uiautomator_parser(self) -> None:
        xml = """<?xml version="1.0" encoding="UTF-8"?>
        <hierarchy rotation="0">
          <node class="android.widget.TextView" text="Bluetooth" package="com.android.settings"
                clickable="true" bounds="[10,20][300,90]" />
        </hierarchy>"""
        snap = parse_uiautomator_xml(xml)
        self.assertEqual(snap.package_name, "com.android.settings")
        self.assertEqual(len(snap.elements), 1)
        self.assertEqual(snap.elements[0].bounds.center_x, 155)

    def test_mcp_initialize_and_dry_run(self) -> None:
        cfg = BrainConfig(model_spec="demo")
        init = handle_mcp_request({"id": 1, "method": "initialize"}, cfg)
        assert init is not None
        self.assertEqual(init["result"]["serverInfo"]["name"], "glide-brain")

        act = handle_mcp_request(
            {"id": 2, "method": "tools/call", "params": {"name": "android_act", "arguments": {"command": "HOME", "dry_run": True}}},
            cfg,
        )
        assert act is not None
        payload = json.loads(act["result"]["content"][0]["text"])
        self.assertEqual(payload["status"], "dry_run")

    def test_ws_frame_encoding(self) -> None:
        frame = encode_ws_frame(b"hello")
        self.assertEqual(frame[0], 0x81)
        self.assertEqual(frame[1], 5)
        self.assertEqual(frame[2:], b"hello")

    def test_server_status_payload(self) -> None:
        srv = GlideBrainServer(BrainConfig(model_spec="demo"))
        st = srv.status_payload()
        self.assertEqual(st["status"], "ok")
        self.assertEqual(st["provider"], "demo")


if __name__ == "__main__":
    unittest.main()
