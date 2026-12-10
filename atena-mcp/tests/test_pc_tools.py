"""The PC lane, tested against a fake hub that speaks the relay.

What breaks silently in production is the contract, not the transport: the
frame shape `atena-sync` expects, the signature that covers the exact JSON
bytes, the correlation by `id`, the ack that keeps the queue from filling, and
the timeout that turns "the PC is asleep" into one sentence instead of a stall.
Everything here runs offline; the "PC" is a callback.
"""

from __future__ import annotations

import base64
import json
import os
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

from cryptography.hazmat.primitives import serialization

from atena_mcp import sign, times
from atena_mcp.server import pc_notify, pc_status

TOKEN = "token-de-teste"
PC_DEVICE = "atena_home"
ENV_NAMES = (
    "ATENA_HUB_URL",
    "ATENA_HUB_TOKEN",
    "ATENA_MCP_PC_DEVICE",
    "ATENA_MCP_PC_REPLY_TO",
    "ATENA_MCP_PC_TIMEOUT",
    "ATENA_MCP_PC_KEY",
    "ATENA_MCP_KEY_FILE",
    # Without this the tools fall back to the operator's real config.toml and
    # a machine that happens to have [pc] filled would change the outcome.
    "XDG_CONFIG_HOME",
)


class FakeRelay:
    """The hub's relay routes, in memory, with a pluggable PC on the inbox."""

    def __init__(self, pc) -> None:
        """``pc(frame)`` receives each pushed frame and may return a reply body."""
        self.pc = pc
        self.frames: list[dict] = []
        self.pushes: list[dict] = []
        self.pulls: list[str] = []
        self.acks: list[tuple[str, int]] = []
        self._seq = 0
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self) -> None:  # noqa: N802 - http.server API
                outer._handle(self, "GET")

            def do_POST(self) -> None:  # noqa: N802 - http.server API
                outer._handle(self, "POST")

            def do_DELETE(self) -> None:  # noqa: N802 - http.server API
                outer._handle(self, "DELETE")

            def log_message(self, *_args: object) -> None:
                pass

        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)

    # -- queue ------------------------------------------------------------
    def enqueue(self, to_device: str, kind: str, payload: str, sender: str) -> int:
        self._seq += 1
        self.frames.append(
            {
                "seq": self._seq,
                "fromDeviceId": sender,
                "toDeviceId": to_device,
                "kind": kind,
                "payload": payload,
                "createdAt": times.now_ms(),
            }
        )
        return self._seq

    # -- HTTP -------------------------------------------------------------
    def _handle(self, handler: BaseHTTPRequestHandler, method: str) -> None:
        length = int(handler.headers.get("Content-Length") or 0)
        raw = handler.rfile.read(length) if length else b""
        body = json.loads(raw) if raw else None
        parsed = urlparse(handler.path)
        query = {key: values[0] for key, values in parse_qs(parsed.query).items()}
        status, payload = self._route(method, parsed.path, query, body)
        encoded = json.dumps(payload).encode()
        handler.send_response(status)
        handler.send_header("Content-Type", "application/json")
        handler.send_header("Content-Length", str(len(encoded)))
        handler.end_headers()
        handler.wfile.write(encoded)

    def _route(self, method: str, path: str, query: dict, body) -> tuple[int, dict]:
        if path == "/api/v1/tools":
            return 200, {"tools": []}
        if path == "/api/v1/stats":
            return 200, {"notes": 0, "cursor": 0, "devices": []}

        parts = path.split("/")
        if len(parts) != 5 or parts[1:4] != ["api", "v1", "relay"]:
            return 404, {"error": "no route"}
        inbox = parts[4]

        if method == "POST":
            self.pushes.append(body or {})
            reply = self.pc(body or {})
            if reply is not None:
                self.enqueue(
                    to_device="jarvis-mcp.relay",
                    kind="controlres",
                    payload=json.dumps(reply),
                    sender=inbox.removesuffix(".relay"),
                )
            return 202, {"ok": True}

        if method == "GET":
            self.pulls.append(inbox)
            since = int(query.get("since") or 0)
            limit = int(query.get("limit") or 50)
            pending = [
                frame
                for frame in self.frames
                if frame["toDeviceId"] == inbox and frame["seq"] > since
            ]
            return 200, {"frames": pending[:limit], "serverTime": times.now_ms()}

        through = int(query.get("through") or 0)
        self.acks.append((inbox, through))
        self.frames = [
            frame for frame in self.frames if not (frame["toDeviceId"] == inbox and frame["seq"] <= through)
        ]
        return 200, {"ok": True}

    # -- lifecycle --------------------------------------------------------
    @property
    def url(self) -> str:
        host, port = self.httpd.server_address
        return f"http://{host}:{port}"

    def __enter__(self) -> "FakeRelay":
        self.thread.start()
        return self

    def __exit__(self, *_exc: object) -> None:
        self.httpd.shutdown()
        self.httpd.server_close()


class PcTestCase(unittest.TestCase):
    """Temp config dir, temp key, env pointed at a fake hub."""

    def setUp(self) -> None:
        self.dir = Path(tempfile.mkdtemp(prefix="atena-pc-"))
        self.addCleanup(lambda: __import__("shutil").rmtree(self.dir, ignore_errors=True))
        saved = {name: os.environ.get(name) for name in ENV_NAMES}

        def restore() -> None:
            for name, value in saved.items():
                if value is None:
                    os.environ.pop(name, None)
                else:
                    os.environ[name] = value

        self.addCleanup(restore)
        # Sandbox the config file too: the tools fall back to
        # `$XDG_CONFIG_HOME/atena-mcp/config.toml`, and the operator's own file
        # must not decide what a test asserts.
        os.environ["XDG_CONFIG_HOME"] = str(self.dir)
        self.key_file = self.dir / "commands.key"

        self.pub_file = self.dir / "commands.pub"
        sign.generate(self.key_file)
        os.environ["ATENA_MCP_PC_DEVICE"] = PC_DEVICE
        os.environ["ATENA_MCP_PC_KEY"] = str(self.key_file)
        os.environ["ATENA_MCP_PC_REPLY_TO"] = "jarvis-mcp"
        # Two seconds is enough for a localhost fake; the 25 s default is for a
        # PC that may be on a cellular poll.
        os.environ["ATENA_MCP_PC_TIMEOUT"] = "2"
        os.environ["ATENA_HUB_TOKEN"] = TOKEN

    def relay(self, pc) -> FakeRelay:
        fake = FakeRelay(pc)
        self.addCleanup(fake.__exit__)
        fake.__enter__()
        os.environ["ATENA_HUB_URL"] = fake.url
        return fake

    def assertSigned(self, frame: dict) -> dict:
        """Verify the frame with the public key and return the JSON body."""
        signature, _, body = frame["payload"].partition(".")
        public = serialization.load_pem_public_key(self.pub_file.read_bytes())
        public.verify(base64.b64decode(signature), body.encode("utf-8"))
        return json.loads(body)


class StatusTest(PcTestCase):
    def test_status_is_signed_and_rendered(self) -> None:
        answer = {
            "op": "controlres",
            "ok": True,
            "action": "status",
            "data": {
                "deviceName": "PC da sala",
                "hostname": "atena-desktop",
                "os": "Linux",
                "osVersion": "6.12",
                "arch": "amd64",
                "user": "dev",
                "uptimeSeconds": 3 * 3_600 + 60,
                "memoryFreeBytes": 6 * 1024**3,
                "memoryTotalBytes": 16 * 1024**3,
                "dataDirFreeBytes": 200 * 1024**3,
                "lanIp": "192.168.15.22",
                "commandsEnabled": True,
            },
            "ts": times.now_ms(),
        }

        seen: list[dict] = []

        def pc(frame):
            seen.append(frame)
            return {**answer, "id": json.loads(frame["payload"].partition(".")[2])["id"]}

        fake = self.relay(pc)
        output = pc_status()

        self.assertIn("PC da sala", output)
        self.assertIn("ligado há 3 h 1 min", output)
        self.assertIn("6,0 GiB livres de 16,0 GiB", output)
        self.assertIn("rede: 192.168.15.22", output)

        push = fake.pushes[0]
        self.assertEqual(push["toDeviceId"], f"{PC_DEVICE}.relay")
        self.assertEqual(push["fromDeviceId"], "jarvis")
        self.assertEqual(push["kind"], "control")
        self.assertLessEqual(push["ttlSeconds"], 60)

        body = self.assertSigned(push)
        self.assertEqual(body["op"], "control")
        self.assertEqual(body["action"], "status")
        self.assertEqual(body["replyTo"], "jarvis-mcp")
        self.assertLess(abs(body["ts"] - times.now_ms()), 5_000)
        self.assertRegex(body["id"], r"^[0-9a-f-]{36}$")

        # The reply is read from this bridge's own inbox, never `jarvis.relay`.
        self.assertEqual(fake.pulls, ["jarvis-mcp.relay"])


class NotifyTest(PcTestCase):
    def test_notify_passes_title_body_and_urgency(self) -> None:
        def pc(frame):
            body = json.loads(frame["payload"].partition(".")[2])
            return {"op": "controlres", "id": body["id"], "ok": True, "action": "notify",
                    "data": {"shown": True}, "ts": times.now_ms()}

        fake = self.relay(pc)
        output = pc_notify("Reunião", "sala 3 às 15h", urgency="critical")

        self.assertIn("notificação enviada ao PC", output)
        body = self.assertSigned(fake.pushes[0])
        self.assertEqual(body["action"], "notify")
        self.assertEqual(body["args"]["title"], "Reunião")
        self.assertEqual(body["args"]["body"], "sala 3 às 15h")
        self.assertEqual(body["args"]["urgency"], "critical")

    def test_a_refused_notify_is_reported_verbatim(self) -> None:
        def pc(frame):
            body = json.loads(frame["payload"].partition(".")[2])
            return {
                "op": "controlres",
                "id": body["id"],
                "ok": False,
                "action": "notify",
                "error": "o PC não conseguiu mostrar a notificação",
                "ts": times.now_ms(),
            }

        self.relay(pc)
        output = pc_notify("Oi")
        self.assertIn("não notifiquei o PC", output)
        self.assertIn("não conseguiu mostrar a notificação", output)


class TimeoutTest(PcTestCase):
    def test_a_pc_that_never_answers_times_out_with_one_sentence(self) -> None:
        self.relay(lambda _frame: None)
        output = pc_status()
        self.assertIn("não respondeu", output)
        self.assertIn(PC_DEVICE, output)

    def test_timeout_is_configured_in_seconds(self) -> None:
        fake = self.relay(lambda _frame: None)
        os.environ["ATENA_MCP_PC_TIMEOUT"] = "0.3"
        output = pc_status()
        self.assertIn("não respondeu em 0 s", output)
        # The frame was pushed and the inbox polled; only the reply never came.
        self.assertEqual(len(fake.pushes), 1)

    def test_acknowledges_what_it_read(self) -> None:
        def pc(frame):
            body = json.loads(frame["payload"].partition(".")[2])
            return {"op": "controlres", "id": body["id"], "ok": True,
                    "action": "status", "data": {}, "ts": times.now_ms()}

        fake = self.relay(pc)
        pc_status()
        self.assertEqual(len(fake.acks), 1)
        inbox, through = fake.acks[0]
        self.assertEqual(inbox, "jarvis-mcp.relay")
        self.assertEqual(through, 1)

    def test_a_foreign_reply_is_ignored(self) -> None:
        """Another bridge's answer must not be mistaken for ours."""
        def pc(frame):
            body = json.loads(frame["payload"].partition(".")[2])
            fake.enqueue("jarvis-mcp.relay", "controlres",
                         json.dumps({"id": "outro-pedido", "ok": True, "data": {}}), "x")
            fake.enqueue("jarvis-mcp.relay", "controlres",
                         json.dumps({"id": body["id"], "ok": True, "action": "status",
                                     "data": {"hostname": "certo"}, "ts": times.now_ms()}), PC_DEVICE)
            return None

        fake = self.relay(pc)
        output = pc_status()
        self.assertIn("certo", output)


class ConfigTest(PcTestCase):
    def test_without_a_pc_the_tool_says_what_is_missing(self) -> None:
        os.environ.pop("ATENA_MCP_PC_DEVICE", None)
        self.relay(lambda _frame: None)
        output = pc_status()
        self.assertIn("nenhum PC configurado", output)
        self.assertIn("[pc]", output)

    def test_without_a_key_the_tool_points_at_gen_keys(self) -> None:
        os.environ["ATENA_MCP_PC_KEY"] = str(self.dir / "nao-existe.key")
        self.relay(lambda _frame: None)
        output = pc_status()
        self.assertIn("--gen-keys", output)


class KeysTest(unittest.TestCase):
    def test_generate_is_idempotent_and_keeps_the_key_private(self) -> None:
        with tempfile.TemporaryDirectory() as raw:
            key_file = Path(raw) / "commands.key"
            key_path, pub_path, created = sign.generate(key_file)
            self.assertTrue(created)
            self.assertEqual(key_path.stat().st_mode & 0o777, 0o600)
            first = pub_path.read_bytes()

            _key, pub_again, created_again = sign.generate(key_file)
            self.assertFalse(created_again)
            self.assertEqual(pub_again.read_bytes(), first)

    def test_the_payload_does_not_verify_once_tampered(self) -> None:
        with tempfile.TemporaryDirectory() as raw:
            key_file = Path(raw) / "commands.key"
            sign.generate(key_file)
            private = sign.load_private(key_file)
            payload = sign.sign_payload(b'{"op":"control","action":"status"}', private)

            signature, _, body = payload.partition(".")
            public = serialization.load_pem_public_key(sign.public_pem(private))
            public.verify(base64.b64decode(signature), body.encode("utf-8"))

            with self.assertRaises(Exception):
                public.verify(base64.b64decode(signature), body.replace("status", "notify").encode("utf-8"))


if __name__ == "__main__":  # pragma: no cover
    unittest.main()
