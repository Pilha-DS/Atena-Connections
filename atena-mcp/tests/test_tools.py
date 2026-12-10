"""Offline tests: a fake hub stands in for the real one.

The point is the wire contract — field names, camelCase, the cursor on create,
the all-day span — because that is what breaks silently against a real hub.
No network, no token, no Jotter.
"""

from __future__ import annotations

import json
import os
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

from atena_mcp import times
from atena_mcp.server import agenda_create, agenda_list, agenda_update, note_create, notes_search

TOKEN = "token-de-teste"


class FakeHub:
    """A one-route-per-call HTTP server that records what reached it."""

    def __init__(self, respond):
        self.respond = respond
        self.calls: list[tuple[str, str, dict, object]] = []
        self.headers: list[dict] = []
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self) -> None:  # noqa: N802 - http.server API
                self._serve("GET")

            def do_POST(self) -> None:  # noqa: N802 - http.server API
                self._serve("POST")

            def _serve(self, method: str) -> None:
                length = int(self.headers.get("Content-Length") or 0)
                raw = self.rfile.read(length) if length else b""
                body = json.loads(raw) if raw else None
                parsed = urlparse(self.path)
                query = {key: values[0] for key, values in parse_qs(parsed.query).items()}
                outer.calls.append((method, parsed.path, query, body))
                outer.headers.append(dict(self.headers))
                status, payload = outer.respond(method, parsed.path, query, body)
                encoded = json.dumps(payload).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(encoded)))
                self.end_headers()
                self.wfile.write(encoded)

            def log_message(self, *_args: object) -> None:
                pass

        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)

    @property
    def url(self) -> str:
        host, port = self.httpd.server_address
        return f"http://{host}:{port}"

    def __enter__(self) -> "FakeHub":
        self.thread.start()
        return self

    def __exit__(self, *_exc: object) -> None:
        self.httpd.shutdown()
        self.httpd.server_close()


class HubTestCase(unittest.TestCase):
    """Wires the config to a fake hub and restores the environment after."""

    def hub(self, respond):
        fake = FakeHub(respond)
        self.addCleanup(fake.__exit__)
        fake.__enter__()
        saved = {name: os.environ.get(name) for name in ("ATENA_HUB_URL", "ATENA_HUB_TOKEN")}
        os.environ["ATENA_HUB_URL"] = fake.url
        os.environ["ATENA_HUB_TOKEN"] = TOKEN

        def restore() -> None:
            for name, value in saved.items():
                if value is None:
                    os.environ.pop(name, None)
                else:
                    os.environ[name] = value

        self.addCleanup(restore)
        return fake


class NotesTest(HubTestCase):
    def test_search_sends_the_query_and_renders_a_note(self) -> None:
        def respond(method, path, query, _body):
            self.assertEqual(method, "GET")
            self.assertEqual(path, "/api/v1/tools/jotter/notes")
            self.assertEqual(query["q"], "reunião")
            return 200, {
                "total": 1,
                "cursor": 9,
                "notes": [
                    {
                        "uuid": "abc",
                        "title": "Reunião de quinta",
                        "content": "levar o relatório",
                        "category": "trabalho",
                        "updatedTime": 1_700_000_000_000,
                    }
                ],
            }

        fake = self.hub(respond)
        output = notes_search(query="reunião")

        self.assertIn("Reunião de quinta", output)
        self.assertIn("uuid=abc", output)
        self.assertIn("levar o relatório", output)
        self.assertEqual(fake.headers[0]["Authorization"], f"Bearer {TOKEN}")

    def test_create_pushes_camel_case_with_the_stats_cursor(self) -> None:
        def respond(method, path, _query, body):
            if path == "/api/v1/stats":
                return 200, {"cursor": 41, "notes": 3}
            self.assertEqual(path, "/api/v1/sync")
            return 200, {"cursor": 42, "serverTime": times.now_ms(), "notes": []}

        fake = self.hub(respond)
        output = note_create(title="Ideia", content="testar a ponte", category="dev")

        self.assertIn("nota criada", output)
        pushed = fake.calls[-1][3]
        self.assertEqual(pushed["cursor"], 41)
        self.assertEqual(pushed["deviceId"], "jarvis")
        note = pushed["notes"][0]
        self.assertEqual(note["title"], "Ideia")
        self.assertEqual(note["category"], "dev")
        self.assertEqual(pushed["categories"], ["dev"])
        self.assertEqual(note["updatedTime"], note["createdTime"])
        self.assertFalse(note["isTrashed"])
        self.assertTrue(note["uuid"])


class AgendaTest(HubTestCase):
    def test_all_day_create_uses_local_midnight(self) -> None:
        def respond(method, path, _query, _body):
            self.assertEqual(path, "/api/v1/tools/agenda/sync")
            return 200, {"cursor": 5, "serverTime": times.now_ms(), "events": []}

        fake = self.hub(respond)
        start = "2026-12-10T15:00"
        output = agenda_create(title="Feriado", start=start, all_day=True)

        self.assertIn("evento criado", output)
        event = fake.calls[-1][3]["events"][0]
        expected = times.day_start_ms(times.to_epoch_ms(start))
        self.assertEqual(event["startTime"], expected)
        self.assertEqual(event["endTime"], times.add_days(expected, 1))
        self.assertTrue(event["allDay"])

    def test_list_filters_by_window_and_sorts(self) -> None:
        base = times.to_epoch_ms("2026-12-10T09:00")

        def respond(_method, path, _query, _body):
            self.assertEqual(path, "/api/v1/tools/agenda/sync")
            return 200, {
                "events": [
                    {"uuid": "b", "title": "Almoço", "startTime": base + 3 * 3_600_000,
                     "endTime": base + 4 * 3_600_000},
                    {"uuid": "a", "title": "Café", "startTime": base,
                     "endTime": base + 3_600_000},
                    {"uuid": "c", "title": "Fora", "startTime": base + 90 * 86_400_000,
                     "endTime": base + 90 * 86_400_000 + 3_600_000},
                ]
            }

        self.hub(respond)
        output = agenda_list(start="2026-12-10T00:00", end="2026-12-10T23:59")

        self.assertIn("2 evento(s)", output)
        self.assertNotIn("Fora", output)
        self.assertLess(output.index("Café"), output.index("Almoço"))

    def test_update_keeps_fields_that_were_not_passed(self) -> None:
        base = times.to_epoch_ms("2026-12-10T09:00")
        existing = {
            "uuid": "u1",
            "title": "Dentista",
            "description": "levar a guia",
            "location": "Clínica",
            "startTime": base,
            "endTime": base + 3_600_000,
            "allDay": False,
            "color": "#ff0000",
            "createdTime": base,
            "updatedTime": base,
        }

        def respond(_method, path, _query, body):
            if body and body.get("events") and body["events"][0]["updatedTime"] > base:
                return 200, {"cursor": 9, "serverTime": times.now_ms(), "events": []}
            self.assertEqual(path, "/api/v1/tools/agenda/sync")
            return 200, {"events": [existing]}

        fake = self.hub(respond)
        output = agenda_update(uuid="u1", start="2026-12-10T10:00")

        self.assertIn("evento atualizado", output)
        pushed = fake.calls[-1][3]["events"][0]
        self.assertEqual(pushed["startTime"], base + 3_600_000)
        # one hour duration kept, untouched fields intact
        self.assertEqual(pushed["endTime"] - pushed["startTime"], 3_600_000)
        self.assertEqual(pushed["description"], "levar a guia")
        self.assertEqual(pushed["location"], "Clínica")
        self.assertEqual(pushed["color"], "#ff0000")


class TimesTest(unittest.TestCase):
    def test_accepts_epoch_and_iso(self) -> None:
        self.assertEqual(times.to_epoch_ms(1_700_000_000_000), 1_700_000_000_000)
        self.assertEqual(times.to_epoch_ms("1700000000000"), 1_700_000_000_000)
        local = times.to_epoch_ms("2026-12-10T15:00")
        self.assertEqual(times.format_ms(local), "2026-12-10 15:00")

    def test_rejects_garbage_with_a_readable_message(self) -> None:
        with self.assertRaises(ValueError) as caught:
            times.to_epoch_ms("quinta que vem")
        self.assertIn("ISO 8601", str(caught.exception))

    def test_format_of_missing_timestamp(self) -> None:
        self.assertEqual(times.format_ms(0), "—")


if __name__ == "__main__":  # pragma: no cover
    unittest.main()
