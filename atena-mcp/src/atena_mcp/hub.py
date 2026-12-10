"""The hub's HTTP API, wrapped in the few calls the tools need.

Endpoints matter (all under ``/api/v1``, authenticated with
``Authorization: Bearer <token>``):

* ``GET  /tools``                      — discovery: which tools the hub hosts
* ``GET  /stats``                      — counts, cursor and known devices
* ``GET  /tools/jotter/notes``         — read-only notes, with search
* ``POST /sync``                       — the notes stream (read + write, LWW)
* ``POST /tools/agenda/sync``          — the agenda stream (read + write, LWW)
* ``POST|GET|DELETE /relay/{id}``      — mailbox used to command the PC

``/sync`` is the legacy path kept for the Jotter clients: notes are applied
only when the pushed ``updatedTime`` is newer, and the same response carries
everything the caller had not seen. It is therefore both the write path and
the pull, and that is why creating a note asks for a cheap cursor first.

The relay routes are a dumb queue: the hub never parses the frame, only stores
it with a size cap, a depth cap and a TTL. That is what lets a signed command
cross a NAT without anything inside the home network becoming reachable.

Nothing here retries. A hub that is down is a fact the assistant should
mention, not hide behind a delay.
"""

from __future__ import annotations

from typing import Any, Iterable

import httpx

from .config import Config

API_PREFIX = "/api/v1"

# Short on purpose: this is called from a spoken conversation, where a 30 s
# stall is worse than saying "o hub não respondeu".
_TIMEOUT = httpx.Timeout(10.0, connect=5.0)

_NOTES_LIMIT_MAX = 500


class HubError(RuntimeError):
    """A failure stated in terms the assistant can read out loud."""


class Hub:
    """One hub, one token. Use it as a context manager."""

    def __init__(self, config: Config) -> None:
        self._config = config
        self._client = httpx.Client(
            base_url=config.url + API_PREFIX,
            timeout=_TIMEOUT,
            headers={
                "Authorization": f"Bearer {config.token}",
                "Accept": "application/json",
                "User-Agent": "atena-mcp/0.1",
            },
        )

    # -- plumbing ---------------------------------------------------------
    @property
    def host(self) -> str:
        """``scheme://host:port`` — safe to print, never includes the token."""
        return self._config.host

    def __enter__(self) -> "Hub":
        return self

    def __exit__(self, *_exc: object) -> None:
        self.close()

    def close(self) -> None:
        self._client.close()

    def _call(self, method: str, path: str, **kwargs: Any) -> Any:
        try:
            response = self._client.request(method, path, **kwargs)
        except httpx.HTTPError:
            raise HubError(
                f"o Atena Hub não respondeu em {self._config.host} — confira a "
                "URL, se o container está de pé e se esta máquina alcança o hub"
            ) from None

        if response.status_code in {401, 403}:
            raise HubError(
                "o Atena Hub recusou o token — confira ATENA_HUB_TOKEN "
                "(ou [hub].token no config.toml); o token aparece no log do "
                "container do hub, na primeira subida"
            )
        if response.status_code >= 400:
            detail = response.text.strip().replace("\n", " ")[:200]
            raise HubError(
                f"o Atena Hub respondeu {response.status_code} em {method} "
                f"{path}: {detail or 'sem detalhe'}"
            )

        try:
            return response.json()
        except ValueError:
            raise HubError(
                f"o Atena Hub respondeu algo que não é JSON em {method} {path} "
                "— a URL provavelmente aponta para outro serviço"
            ) from None

    # -- discovery --------------------------------------------------------
    def tools(self) -> dict[str, Any]:
        """Which tools this hub hosts (jotter, agenda, …)."""
        return self._call("GET", "/tools")

    def stats(self) -> dict[str, Any]:
        """Note counts, the notes cursor and the devices that synced."""
        return self._call("GET", "/stats")

    # -- notes ------------------------------------------------------------
    def notes(
        self,
        query: str = "",
        category: str = "",
        limit: int = 10,
        updated_after: int = 0,
        include_trashed: bool = False,
    ) -> dict[str, Any]:
        """Read-only search over the shared notes table."""
        params: dict[str, Any] = {
            "limit": max(1, min(int(limit), _NOTES_LIMIT_MAX)),
            "updatedAfter": int(updated_after),
        }
        if query.strip():
            params["q"] = query.strip()
        if category.strip():
            params["category"] = category.strip()
        if include_trashed:
            params["includeTrashed"] = "1"
        return self._call("GET", "/tools/jotter/notes", params=params)

    def note(self, uuid: str) -> dict[str, Any]:
        return self._call("GET", f"/tools/jotter/notes/{uuid}")

    def sync(
        self,
        notes: Iterable[dict] = (),
        cursor: int = 0,
        categories: Iterable[str] = (),
    ) -> dict[str, Any]:
        """Push notes into the shared stream, pulling whatever is newer.

        ``categories`` only *adds* to the hub's list (an unknown name gets
        inserted, a known one is ignored) — it never removes anything, so
        sending a note's category keeps the Jotter sidebar in step without
        touching the rest.
        """
        payload = {
            "cursor": int(cursor),
            "deviceId": self._config.device_id,
            "deviceName": self._config.device_name,
            "notes": list(notes),
            "deletions": [],
            "categories": [name for name in categories if name],
        }
        return self._call("POST", "/sync", json=payload)

    def notes_cursor(self) -> int:
        """The current notes cursor, or 0 when ``/stats`` is unavailable.

        Asking for the cursor keeps a create from dragging the whole notes
        table back in the response body.
        """
        try:
            return int(self.stats().get("cursor") or 0)
        except HubError:
            return 0

    # -- agenda -----------------------------------------------------------
    def agenda(
        self,
        events: Iterable[dict] = (),
        deletions: Iterable[dict] = (),
        cursor: int = 0,
    ) -> dict[str, Any]:
        """One round of the agenda stream: push what is here, pull the rest."""
        payload = {
            "cursor": int(cursor),
            "deviceId": self._config.device_id,
            "deviceName": self._config.device_name,
            "events": list(events),
            "deletions": list(deletions),
        }
        return self._call("POST", "/tools/agenda/sync", json=payload)

    def agenda_events(self) -> list[dict[str, Any]]:
        """Pull every event the hub knows (cursor 0)."""
        return list(self.agenda(cursor=0).get("events") or [])

    # -- relay ------------------------------------------------------------
    def relay_push(
        self,
        to_device: str,
        kind: str,
        payload: str,
        ttl_seconds: int = 60,
    ) -> None:
        """Drop one opaque frame in another device's mailbox.

        ``to_device`` is the full inbox name, ``<deviceId>.relay`` — the hub
        treats it as an id, not as a path segment it adds to.
        """
        self._call(
            "POST",
            f"/relay/{to_device}",
            json={
                "fromDeviceId": self._config.device_id,
                "toDeviceId": to_device,
                "kind": kind,
                "payload": payload,
                "ttlSeconds": int(ttl_seconds),
            },
        )

    def relay_frames(
        self,
        inbox: str,
        since: int = 0,
        limit: int = 50,
    ) -> list[dict[str, Any]]:
        """Frames sitting in ``inbox`` after sequence ``since``."""
        body = self._call(
            "GET",
            f"/relay/{inbox}",
            params={"since": int(since), "limit": int(limit)},
        )
        return list(body.get("frames") or [])

    def relay_ack(self, inbox: str, through: int) -> None:
        """Let the hub drop everything up to ``through`` — else the queue fills."""
        self._call("DELETE", f"/relay/{inbox}", params={"through": int(through)})
