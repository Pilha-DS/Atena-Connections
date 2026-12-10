"""Commanding the PC through the hub's relay mailbox.

The server cannot dial into a home network, and opening a port to it would be
the wrong answer anyway. The hub is the meeting point: Jarvis drops a signed
`control` frame in ``<pcDeviceId>.relay``, the `atena-sync` daemon on the PC
polls that inbox every few seconds, executes what the signature allows and
answers in ``<replyTo>.relay`` — this process's own inbox, not the shared
``jarvis.relay`` one, so an unrelated consumer cannot eat the answer.

The frame is signed (see :mod:`atena_mcp.sign`); the reply is not, because it
only reports what happened, it cannot change anything, and it is bound to the
``id`` this side generated.

Timeouts are part of the contract: a spoken conversation tolerates "o PC não
respondeu", never a two-minute stall.
"""

from __future__ import annotations

import json
import time
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable

from . import sign, times
from .config import PcConfig
from .hub import Hub, HubError

KIND_CONTROL = "control"
KIND_RESULT = "controlres"
OP_CONTROL = "control"

# The hub expires a frame in at most 300 s; the daemon refuses a command whose
# timestamp drifted more than 240 s. One minute is well inside both windows.
FRAME_TTL_SECONDS = 60

# Cheap enough to feel instant, slow enough not to hammer the hub.
POLL_SECONDS = 0.4


class PcError(RuntimeError):
    """The PC side failed in a way the assistant should say out loud."""


class PcTimeout(PcError):
    """The PC is configured but did not answer in time."""


@dataclass(frozen=True)
class PcAnswer:
    """One ``controlres`` body, already correlated with its request."""

    id: str
    action: str
    ok: bool
    error: str = ""
    data: dict[str, Any] = None  # type: ignore[assignment]

    def __post_init__(self) -> None:
        object.__setattr__(self, "data", dict(self.data or {}))


class Pc:
    """One desktop, addressed by its relay id."""

    def __init__(
        self,
        hub: Hub,
        config: PcConfig,
        key_file: Path | None = None,
        *,
        sleep: Callable[[float], None] = time.sleep,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        self._hub = hub
        self._config = config
        self._key_file = key_file or config.key_file
        self._sleep = sleep
        self._clock = clock

    @property
    def device_id(self) -> str:
        return self._config.device_id

    # -- actions ----------------------------------------------------------
    def status(self, timeout: float | None = None) -> PcAnswer:
        """Facts about the machine: hostname, uptime, memory, disk, address."""
        return self.run("status", {}, timeout=timeout)

    def notify(
        self,
        title: str,
        body: str = "",
        urgency: str = "",
        timeout: float | None = None,
    ) -> PcAnswer:
        """A desktop notification, shown by the daemon in the user's session."""
        args: dict[str, Any] = {"title": title, "body": body}
        if urgency:
            args["urgency"] = urgency
        return self.run("notify", args, timeout=timeout)

    # -- plumbing ---------------------------------------------------------
    def run(
        self,
        action: str,
        args: dict[str, Any] | None = None,
        timeout: float | None = None,
    ) -> PcAnswer:
        """Sign one command, drop it in the PC's inbox, wait for the answer."""
        try:
            key = sign.load_private(self._key_file)
        except sign.SigningError as exc:
            raise PcError(str(exc)) from None

        request_id = str(uuid.uuid4())
        body = json.dumps(
            {
                "op": OP_CONTROL,
                "id": request_id,
                "action": action,
                "args": args or {},
                "ts": times.now_ms(),
                "replyTo": self._config.reply_to,
            },
            separators=(",", ":"),
            ensure_ascii=False,
        ).encode("utf-8")

        inbox = f"{self.device_id}.relay"
        try:
            self._hub.relay_push(
                to_device=inbox,
                kind=KIND_CONTROL,
                payload=sign.sign_payload(body, key),
                ttl_seconds=FRAME_TTL_SECONDS,
            )
        except HubError as exc:
            raise PcError(f"não consegui entregar o comando ao PC: {exc}") from None

        return self._await(request_id, action, timeout)

    def _await(
        self,
        request_id: str,
        action: str,
        timeout: float | None,
    ) -> PcAnswer:
        """Poll our reply inbox until the matching `controlres` shows up."""
        reply_inbox = f"{self._config.reply_to}.relay"
        limit = self._config.timeout_seconds if timeout is None else timeout
        deadline = self._clock() + limit
        since = 0
        try:
            while True:
                for frame in self._hub.relay_frames(reply_inbox, since=since):
                    since = max(since, int(frame.get("seq") or 0))
                    answer = _decode(frame, request_id)
                    if answer is not None:
                        return answer
                if self._clock() >= deadline:
                    raise PcTimeout(
                        f"o PC ({self.device_id}) não respondeu em "
                        f"{limit:.0f} s — ele está ligado e com o atena-sync rodando?"
                    )
                self._sleep(POLL_SECONDS)
        finally:
            # Whatever arrived, it was addressed to this inbox and this process
            # is the only reader. Leaving it behind would pile up until the TTL.
            if since > 0:
                try:
                    self._hub.relay_ack(reply_inbox, through=since)
                except HubError:
                    pass


def _decode(frame: dict[str, Any], request_id: str) -> PcAnswer | None:
    """The answer to ``request_id``, or ``None`` for someone else's frame."""
    if frame.get("kind") != KIND_RESULT:
        return None
    try:
        body = json.loads(frame.get("payload") or "{}")
    except (TypeError, ValueError):
        return None
    if not isinstance(body, dict) or body.get("id") != request_id:
        return None
    return PcAnswer(
        id=request_id,
        action=str(body.get("action") or ""),
        ok=bool(body.get("ok")),
        error=str(body.get("error") or ""),
        data=body.get("data") if isinstance(body.get("data"), dict) else {},
    )
