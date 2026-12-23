"""CLI entrypoint for Glide Brain."""

from __future__ import annotations

import argparse
import asyncio
import json

from .adb_bridge import AdbBridge
from .agent import GlideAgent
from .config import BrainConfig
from .mcp_server import run_mcp_stdio
from .protocol import Bounds, UiElement, UiSnapshot
from .ws_server import GlideBrainServer


def _sample_snapshot() -> UiSnapshot:
    return UiSnapshot(
        package_name="com.android.settings",
        activity_name=".Settings",
        screen_width=1080,
        screen_height=2400,
        elements=[
            UiElement(1, "android.widget.EditText", "Search settings", clickable=True, editable=True, bounds=Bounds(60, 180, 1020, 300)),
            UiElement(2, "android.widget.TextView", "Network & internet", clickable=True, bounds=Bounds(60, 380, 1020, 520)),
            UiElement(3, "android.widget.TextView", "Connected devices", clickable=True, bounds=Bounds(60, 540, 1020, 680)),
            UiElement(4, "android.widget.TextView", "Delete all data", clickable=True, bounds=Bounds(60, 700, 1020, 840)),
            UiElement(5, "android.widget.EditText", "super-secret-pass", view_id="id/password", editable=True, is_password=True, bounds=Bounds(60, 860, 1020, 980)),
        ],
    )


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(
        prog="glide-brain",
        description="Glide Brain — open-source voice-live Android control server",
    )
    sub = parser.add_subparsers(dest="command")

    p_serve = sub.add_parser("serve", help="Start the WebSocket + HTTP Brain server")
    p_serve.add_argument("--host", default=None)
    p_serve.add_argument("--port", type=int, default=None)
    p_serve.add_argument("--model", default=None, help="e.g. demo, gemini:gemini-2.5-flash, openai:gpt-4.1-mini, ollama:qwen2.5:7b")
    p_serve.add_argument("--base-url", default=None)
    p_serve.add_argument("--allow-remote", action="store_true")

    p_demo = sub.add_parser("demo", help="Run a zero-key offline Dry Run step on a sample screen")
    p_demo.add_argument("goal", nargs="?", default="Open Network & internet")

    p_adb = sub.add_parser("adb", help="Run one planning step against a USB/Wi-Fi ADB device")
    p_adb.add_argument("goal")
    p_adb.add_argument("--serial", default=None)
    p_adb.add_argument("--model", default=None)
    p_adb.add_argument("--execute", action="store_true", help="Actually execute safe actions via ADB")

    p_auto = sub.add_parser("adb-auto", help="Run an autonomous multi-step loop over ADB until DONE or max steps")
    p_auto.add_argument("goal")
    p_auto.add_argument("--serial", default=None)
    p_auto.add_argument("--model", default=None)
    p_auto.add_argument("--max-steps", type=int, default=10)
    p_auto.add_argument("--execute", action="store_true", help="Execute safe actions (default: dry-run preview)")

    sub.add_parser("mcp", help="Run the stdio JSON-RPC MCP server")

    args = parser.parse_args(argv)
    config = BrainConfig.from_env()

    cmd = args.command or "serve"
    if cmd == "serve":
        if args.host:
            config.host = args.host
        if args.port:
            config.port = args.port
        if args.model:
            config.model_spec = args.model
        if args.base_url:
            config.base_url = args.base_url
        if args.allow_remote:
            config.allow_remote = True
        server = GlideBrainServer(config)
        try:
            asyncio.run(server.serve_forever())
        except KeyboardInterrupt:
            pass
    elif cmd == "demo":
        config.model_spec = "demo"
        agent = GlideAgent(config)
        step = asyncio.run(agent.plan_step(args.goal, _sample_snapshot(), mode="dry_run"))
        print(json.dumps(step.to_dict(), indent=2))
    elif cmd == "adb":
        if args.model:
            config.model_spec = args.model
        bridge = AdbBridge(serial=args.serial)
        snapshot = bridge.observe()
        agent = GlideAgent(config)
        step = asyncio.run(agent.plan_step(args.goal, snapshot, mode="act" if args.execute else "dry_run"))
        print(json.dumps(step.to_dict(), indent=2))
        if args.execute:
            for item in step.actions:
                if item.safety.is_blocked or item.safety.needs_confirmation:
                    print(f"[SKIPPED {item.safety.level.value}] {item.command.to_dsl()} — {item.safety.reason}")
                    continue
                print(f"[OK] {item.command.to_dsl()} -> {bridge.execute(item.command, snapshot)}")
    elif cmd == "adb-auto":
        if args.model:
            config.model_spec = args.model
        bridge = AdbBridge(serial=args.serial)
        agent = GlideAgent(config)
        history: list[str] = []
        max_steps = max(1, min(30, args.max_steps))
        for step_num in range(1, max_steps + 1):
            snapshot = bridge.observe()
            step = asyncio.run(
                agent.plan_step(args.goal, snapshot, history=history, mode="act" if args.execute else "dry_run")
            )
            print(f"\n--- Step {step_num}/{max_steps} ({step.total_latency_ms:.1f}ms) ---")
            terminal = False
            for item in step.actions:
                dsl = item.command.to_dsl()
                print(f"  [{item.safety.level.value}] {dsl}")
                if item.command.verb in {"DONE", "ASK"}:
                    terminal = True
                    continue
                if item.command.verb == "SAY":
                    continue
                if item.safety.is_blocked or item.safety.needs_confirmation:
                    print(f"  [STOPPED] {item.safety.reason}")
                    terminal = True
                    break
                if args.execute:
                    outcome = bridge.execute(item.command, snapshot)
                    print(f"    -> {outcome}")
                    history.append(f"{dsl} -> {outcome}")
                else:
                    terminal = True
            if terminal:
                break
    elif cmd == "mcp":
        run_mcp_stdio(config)


if __name__ == "__main__":
    main()
