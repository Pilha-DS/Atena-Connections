"""Time conversion, in one place.

Every timestamp on the hub is epoch milliseconds (``startTime``,
``updatedTime``, ``deletedAt``). A language model, on the other hand, produces
ISO strings — and a person says "amanhã às 15h" and expects the assistant to
work that out. The tools therefore accept both and convert here.

Naive values are read as the machine's local time, which is what someone
typing ``2026-12-10T15:00`` means.
"""

from __future__ import annotations

import datetime as dt
import time

DAY = dt.timedelta(days=1)


def now_ms() -> int:
    return int(time.time() * 1000)


def to_epoch_ms(value: object, field: str = "horário") -> int:
    """Accept epoch milliseconds or ISO 8601; return epoch milliseconds."""
    if isinstance(value, bool):
        raise ValueError(f"{field} inválido: {value!r}")
    if isinstance(value, (int, float)):
        return int(value)

    text = str(value or "").strip()
    if not text:
        raise ValueError(f"{field} vazio")
    if text.lstrip("-").isdigit():
        return int(text)

    # ``fromisoformat`` in 3.11 handles "Z" and offsets, but a trailing "Z"
    # on a bare date is noise from the model, so normalise it first.
    candidate = text.replace("Z", "+00:00") if "T" in text else text
    try:
        parsed = dt.datetime.fromisoformat(candidate)
    except ValueError:
        raise ValueError(
            f"{field} inválido: {text!r} — use ISO 8601 "
            "(2026-12-10T15:00) ou epoch em milissegundos"
        ) from None

    if parsed.tzinfo is None:
        parsed = parsed.astimezone()
    return int(parsed.timestamp() * 1000)


def format_ms(ms: object) -> str:
    """Local ``YYYY-MM-DD HH:MM`` for reading out loud."""
    try:
        value = int(ms or 0)
    except (TypeError, ValueError):
        return "—"
    if value <= 0:
        return "—"
    return dt.datetime.fromtimestamp(value / 1000).astimezone().strftime(
        "%Y-%m-%d %H:%M"
    )


def ago(ms: object) -> str:
    """Coarse "há 3 min" for device bookkeeping."""
    try:
        value = int(ms or 0)
    except (TypeError, ValueError):
        return "desconhecido"
    if value <= 0:
        return "desconhecido"
    minutes = max(0, (now_ms() - value) // 60_000)
    if minutes < 1:
        return "agora"
    if minutes < 60:
        return f"há {minutes} min"
    hours = minutes // 60
    if hours < 24:
        return f"há {hours} h"
    return f"há {hours // 24} d"


def add_days(ms: int, days: int) -> int:
    """Shift by whole local days, so a DST change does not move the hour."""
    local = dt.datetime.fromtimestamp(ms / 1000).astimezone()
    return int((local + dt.timedelta(days=days)).timestamp() * 1000)


def day_start_ms(ms: int) -> int:
    """Local midnight of the day that contains ``ms``."""
    local = dt.datetime.fromtimestamp(ms / 1000).astimezone()
    start = local.replace(hour=0, minute=0, second=0, microsecond=0)
    return int(start.timestamp() * 1000)


def all_day_span(ms: int) -> tuple[int, int]:
    """The hub's definition of all-day: local midnight to the next one."""
    start = dt.datetime.fromtimestamp(day_start_ms(ms) / 1000).astimezone()
    end = start + DAY
    return int(start.timestamp() * 1000), int(end.timestamp() * 1000)
