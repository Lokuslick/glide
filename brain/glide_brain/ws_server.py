"""Zero-dependency asyncio WebSocket (RFC 6455) + HTTP status server for Glide Brain.

Endpoints:
- ``GET /health``      -> JSON health probe
- ``GET /api/status``  -> Provider, model, safety config, p50 latency
- ``GET /ws``          -> Full-duplex JSON WebSocket protocol with the Android app
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import struct
from typing import Any

from .agent import GlideAgent
from .config import BrainConfig
from .protocol import UiSnapshot
from .providers import ProviderError

_WS_MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"


def _ws_accept_key(client_key: str) -> str:
    digest = hashlib.sha1((client_key.strip() + _WS_MAGIC).encode("utf-8")).digest()
    return base64.b64encode(digest).decode("ascii")


def encode_ws_frame(payload: bytes, opcode: int = 0x1) -> bytes:
    """Encode an unmasked server-to-client WebSocket frame."""
    header = bytearray([0x80 | (opcode & 0x0F)])
    length = len(payload)
    if length < 126:
        header.append(length)
    elif length < 65536:
        header.append(126)
        header.extend(struct.pack("!H", length))
    else:
        header.append(127)
        header.extend(struct.pack("!Q", length))
    return bytes(header) + payload


async def read_ws_frame(reader: asyncio.StreamReader) -> tuple[int, bytes] | None:
    """Read one WebSocket frame (handles masking and extended lengths)."""
    try:
        head = await reader.readexactly(2)
    except asyncio.IncompleteReadError:
        return None
    opcode = head[0] & 0x0F
    masked = (head[1] & 0x80) != 0
    length = head[1] & 0x7F
    try:
        if length == 126:
            length = struct.unpack("!H", await reader.readexactly(2))[0]
        elif length == 127:
            length = struct.unpack("!Q", await reader.readexactly(8))[0]
        if length > 16 * 1024 * 1024:  # 16 MB safety cap
            return 0x8, b""
        mask_key = await reader.readexactly(4) if masked else b""
        raw = await reader.readexactly(length)
    except asyncio.IncompleteReadError:
        return None
    if masked:
        raw = bytes(b ^ mask_key[i % 4] for i, b in enumerate(raw))
    return opcode, raw


class GlideBrainServer:
    def __init__(self, config: BrainConfig, agent: GlideAgent | None = None):
        self.config = config
        self.agent = agent or GlideAgent(config)
        self._server: asyncio.AbstractServer | None = None
        self.active_clients = 0

    def status_payload(self) -> dict[str, Any]:
        return {
            "service": "glide-brain",
            "status": "ok",
            "provider": self.agent.provider.name,
            "model": self.agent.provider.model,
            "strict_safety": self.config.strict_safety,
            "redact_sensitive": self.config.redact_sensitive,
            "active_clients": self.active_clients,
            "p50_latency_ms": self.agent.p50_latency_ms(),
        }

    async def _send_json(self, writer: asyncio.StreamWriter, obj: dict[str, Any]) -> None:
        data = json.dumps(obj).encode("utf-8")
        writer.write(encode_ws_frame(data, opcode=0x1))
        await writer.drain()

    async def _send_http_json(
        self, writer: asyncio.StreamWriter, status: str, obj: dict[str, Any]
    ) -> None:
        body = json.dumps(obj).encode("utf-8")
        headers = (
            f"HTTP/1.1 {status}\r\n"
            "Content-Type: application/json\r\n"
            f"Content-Length: {len(body)}\r\n"
            "Connection: close\r\n"
            "\r\n"
        ).encode("utf-8")
        writer.write(headers + body)
        await writer.drain()

    async def handle_client(
        self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter
    ) -> None:
        try:
            raw_head = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=10.0)
        except Exception:
            writer.close()
            return

        lines = raw_head.decode("utf-8", errors="replace").split("\r\n")
        if not lines:
            writer.close()
            return
        req_parts = lines[0].split()
        if len(req_parts) < 2:
            writer.close()
            return
        path = req_parts[1].split("?", 1)[0]
        headers: dict[str, str] = {}
        for line in lines[1:]:
            if ":" in line:
                k, v = line.split(":", 1)
                headers[k.strip().lower()] = v.strip()

        if path == "/health":
            await self._send_http_json(writer, "200 OK", {"status": "ok"})
            writer.close()
            return
        if path == "/api/status":
            await self._send_http_json(writer, "200 OK", self.status_payload())
            writer.close()
            return

        if path != "/ws" or headers.get("upgrade", "").lower() != "websocket":
            await self._send_http_json(writer, "404 Not Found", {"error": "Use /ws, /health, or /api/status"})
            writer.close()
            return

        ws_key = headers.get("sec-websocket-key", "")
        if not ws_key:
            await self._send_http_json(writer, "400 Bad Request", {"error": "Missing Sec-WebSocket-Key"})
            writer.close()
            return

        accept = _ws_accept_key(ws_key)
        handshake = (
            "HTTP/1.1 101 Switching Protocols\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Accept: {accept}\r\n"
            "\r\n"
        ).encode("utf-8")
        writer.write(handshake)
        await writer.drain()

        self.active_clients += 1
        cancelled = False
        try:
            await self._send_json(writer, {"type": "hello", **self.status_payload()})
            while True:
                frame = await read_ws_frame(reader)
                if frame is None:
                    break
                opcode, payload = frame
                if opcode == 0x8:  # Close
                    break
                if opcode == 0x9:  # Ping
                    writer.write(encode_ws_frame(payload, opcode=0xA))
                    await writer.drain()
                    continue
                if opcode != 0x1:
                    continue

                try:
                    msg = json.loads(payload.decode("utf-8"))
                except json.JSONDecodeError:
                    await self._send_json(writer, {"type": "error", "message": "Invalid JSON message"})
                    continue

                msg_type = str(msg.get("type", ""))
                if msg_type == "ping":
                    await self._send_json(writer, {"type": "pong"})
                elif msg_type == "status":
                    await self._send_json(writer, {"type": "status", **self.status_payload()})
                elif msg_type == "cancel":
                    cancelled = True
                    await self._send_json(writer, {"type": "cancelled", "message": "Active loop halted"})
                elif msg_type == "step":
                    cancelled = False
                    goal = str(msg.get("goal", "")).strip()
                    if not goal:
                        await self._send_json(writer, {"type": "error", "message": "Missing goal"})
                        continue
                    mode = str(msg.get("mode", "act"))
                    history = [str(h) for h in (msg.get("history") or [])]
                    snapshot = UiSnapshot.from_dict(msg.get("snapshot") or {})
                    request_id = msg.get("request_id")
                    try:
                        step = await self.agent.plan_step(goal, snapshot, history=history, mode=mode)
                        print(
                            f"[Brain] step goal={goal!r} -> {[a.command.to_dsl() for a in step.actions]} "
                            f"({step.total_latency_ms:.1f}ms)"
                        )
                        if cancelled:
                            continue
                        for planned in step.actions:
                            await self._send_json(
                                writer,
                                {
                                    "type": "action",
                                    "request_id": request_id,
                                    "mode": mode,
                                    **planned.to_dict(),
                                },
                            )
                        await self._send_json(
                            writer,
                            {
                                "type": "step_complete",
                                "request_id": request_id,
                                **step.to_dict(),
                            },
                        )
                    except ProviderError as exc:
                        await self._send_json(
                            writer,
                            {"type": "error", "request_id": request_id, "message": str(exc)},
                        )
                else:
                    await self._send_json(
                        writer, {"type": "error", "message": f"Unknown message type: {msg_type}"}
                    )
        except (ConnectionResetError, BrokenPipeError, OSError):
            pass
        finally:
            self.active_clients = max(0, self.active_clients - 1)
            try:
                writer.close()
            except Exception:
                pass

    async def start(self) -> tuple[str, int]:
        bind_host = self.config.host
        if bind_host == "0.0.0.0" and not self.config.allow_remote:
            raise ValueError("Refusing to bind 0.0.0.0 without --allow-remote (or GLIDE_ALLOW_REMOTE=1).")
        self._server = await asyncio.start_server(
            self.handle_client, bind_host, self.config.port
        )
        sockets = self._server.sockets or []
        addr = sockets[0].getsockname() if sockets else (bind_host, self.config.port)
        return str(addr[0]), int(addr[1])

    async def serve_forever(self) -> None:
        host, port = await self.start()
        print(
            f"Glide Brain listening on ws://{host}:{port}/ws "
            f"(provider={self.agent.provider.name}, model={self.agent.provider.model}, "
            f"strict_safety={self.config.strict_safety})"
        )
        assert self._server is not None
        async with self._server:
            await self._server.serve_forever()

    async def close(self) -> None:
        if self._server is not None:
            self._server.close()
            await self._server.wait_closed()
