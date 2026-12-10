"""MCP server: the Atena Hub as tools the brain can call.

Registered in ``mcp.json`` (desktop) or at ``$JARVIS_DATA_DIR/mcp.json``
(headless pod). The app talks JSON-RPC over stdio; this process never listens
on a port, so the hub token stays in this process environment.

Tool names are English because every other tool in the app is; the messages
that reach the user are pt-BR, because the conversation is.
"""

from __future__ import annotations

import logging
import sys
import uuid as uuidlib
from contextlib import contextmanager
from typing import Any, Iterator

from mcp.server.fastmcp import FastMCP

from . import sign, times
from .config import ConfigError, config_path, load_config
from .hub import Hub, HubError
from .pc import Pc, PcError

# The stdio transport shares its stderr with the app's logs; httpx logs every
# request at INFO, which would put two lines per tool call in Jarvis's log for
# nothing. Warnings still come through.
logging.getLogger("httpx").setLevel(logging.WARNING)

mcp = FastMCP("atena-hub")

MINUTE_MS = 60_000
_PREVIEW_CHARS = 180


# ---------------------------------------------------------------------------
# plumbing
# ---------------------------------------------------------------------------
@contextmanager
def _client() -> Iterator[Hub]:
    """Open the hub for one tool call.

    Config is read per call, not at import: a pod that starts before the Secret
    is patched, or a desktop where the user is still filling the token, must
    not take the whole MCP server down at startup.
    """
    hub = Hub(load_config())
    try:
        yield hub
    finally:
        hub.close()


def _short(text: object, limit: int = _PREVIEW_CHARS) -> str:
    flat = " ".join(str(text or "").split())
    if len(flat) <= limit:
        return flat
    return flat[: limit - 1].rstrip() + "…"


@contextmanager
def _pc() -> Iterator[Pc]:
    """Open the PC client for one tool call, refusing early when unconfigured."""
    config = load_config()
    if config.pc is None:
        raise ConfigError(
            "nenhum PC configurado: crie a seção [pc] com device_id (o id do "
            "atena-sync do PC) em " + str(config_path())
        )
    with Hub(config) as hub:
        yield Pc(hub, config.pc)


def _gib(value: object) -> str:
    """Bytes as GiB with one decimal, or a dash when the PC did not send it."""
    try:
        size = float(value)  # type: ignore[arg-type]
    except (TypeError, ValueError):
        return "—"
    return f"{size / 1024 / 1024 / 1024:.1f} GiB".replace(".", ",")


def _uptime(seconds: object) -> str:
    try:
        total = int(seconds)  # type: ignore[arg-type]
    except (TypeError, ValueError):
        return "—"
    days, rest = divmod(max(total, 0), 86_400)
    hours, rest = divmod(rest, 3_600)
    minutes = rest // 60
    if days:
        return f"{days} d {hours} h"
    if hours:
        return f"{hours} h {minutes} min"
    return f"{minutes} min"


def _skew_warning(server_time: object) -> str:
    """Warn only when the drift is big enough to decide a conflict."""
    try:
        drift = int(server_time or 0) - times.now_ms()
    except (TypeError, ValueError):
        return ""
    if abs(drift) < 2 * MINUTE_MS:
        return ""
    direction = "à frente" if drift > 0 else "atrás"
    minutes = abs(drift) // MINUTE_MS
    return (
        f"\natenção: o relógio desta máquina está {minutes} min {direction} do "
        "hub. O desempate de conflito é pelo horário de quem escreve, então "
        "relógio errado faz a escrita errada vencer."
    )


def _note_line(note: dict[str, Any]) -> str:
    flags = []
    if note.get("isPinned"):
        flags.append("fixada")
    if note.get("isTrashed"):
        flags.append("na lixeira")
    if note.get("isEncrypted"):
        flags.append("criptografada")
    suffix = f" ({', '.join(flags)})" if flags else ""
    category = note.get("category") or "sem categoria"
    return (
        f"- {note.get('title') or '(sem título)'} [{category}]{suffix}\n"
        f"  uuid={note.get('uuid')} · atualizada {times.format_ms(note.get('updatedTime'))}\n"
        f"  {_short(note.get('content')) or '(sem texto)'}"
    )


def _event_line(event: dict[str, Any]) -> str:
    start = times.format_ms(event.get("startTime"))
    if event.get("allDay"):
        when = f"{start[:10]} (dia inteiro)"
    else:
        when = f"{start}–{times.format_ms(event.get('endTime'))[11:]}"
    where = event.get("location") or ""
    place = f" · local: {where}" if where else ""
    return (
        f"- {when} · {event.get('title') or '(sem título)'}"
        f"{place} · uuid={event.get('uuid')}"
    )


# ---------------------------------------------------------------------------
# tools
# ---------------------------------------------------------------------------
@mcp.tool()
def hub_status() -> str:
    """Check the Atena Hub: reachable, token accepted, how much is stored.

    Use it when the other hub tools start failing, before creating anything
    important, or when the user asks whether notes and agenda are in sync.
    """
    try:
        with _client() as hub:
            tools = hub.tools()
            stats = hub.stats()
            host = hub.host
    except (ConfigError, HubError) as exc:
        return f"Atena Hub indisponível: {exc}"

    hosted = ", ".join(
        f"{item.get('name') or item.get('id')} {item.get('version') or ''}".strip()
        for item in (tools.get("tools") or [])
    ) or "nenhuma ferramenta anunciada"
    devices = [
        f"{device.get('name') or device.get('id')} ({times.ago(device.get('lastSeen'))})"
        for device in (stats.get("devices") or [])
    ]
    lines = [
        f"Atena Hub OK em {host}",
        f"notas: {stats.get('notes', 0)} (lixeira: {stats.get('trashed', 0)}) "
        f"· cursor {stats.get('cursor', 0)}",
        f"ferramentas: {hosted}",
        f"dispositivos: {', '.join(devices) if devices else 'nenhum ainda'}",
    ]
    return "\n".join(lines)


@mcp.tool()
def notes_search(
    query: str = "",
    category: str = "",
    limit: int = 10,
    updated_after: str = "",
    include_trashed: bool = False,
) -> str:
    """Search the shared Jotter notes by text and/or category.

    Args:
        query: words to look for in the title and body. Empty lists the newest.
        category: exact category filter, when the user names one.
        limit: how many notes to return, 1 to 500.
        updated_after: ISO 8601 or epoch ms; only notes changed after it.
        include_trashed: include notes sitting in the trash.
    """
    try:
        after = times.to_epoch_ms(updated_after, "updated_after") if updated_after else 0
        with _client() as hub:
            result = hub.notes(
                query=query,
                category=category,
                limit=limit,
                updated_after=after,
                include_trashed=include_trashed,
            )
    except ValueError as exc:
        return f"parâmetro inválido: {exc}"
    except (ConfigError, HubError) as exc:
        return f"Atena Hub indisponível: {exc}"

    notes = result.get("notes") or []
    if not notes:
        where = f" para {query!r}" if query else ""
        return f"nenhuma nota encontrada{where} no Atena Hub"

    header = f"{len(notes)} nota(s) de {result.get('total', len(notes))} no hub:"
    return "\n".join([header, *(_note_line(note) for note in notes)])


@mcp.tool()
def note_get(uuid: str) -> str:
    """Read one note in full, by the uuid returned by ``notes_search``.

    Use it before quoting a note or answering a question about its content.
    """
    identifier = (uuid or "").strip()
    if not identifier:
        return "informe o uuid da nota (o notes_search devolve)"
    try:
        with _client() as hub:
            note = hub.note(identifier)
    except (ConfigError, HubError) as exc:
        return f"Atena Hub indisponível: {exc}"

    if note.get("isEncrypted"):
        body = (
            "(nota criptografada: o hub guarda só o ciphertext e o Jarvis não "
            "tem a senha — abra no Jotter para ler)"
        )
    else:
        body = note.get("content") or "(sem texto)"
    flags = [name for name, on in (
        ("fixada", note.get("isPinned")),
        ("na lixeira", note.get("isTrashed")),
    ) if on]
    header = (
        f"{note.get('title') or '(sem título)'} "
        f"[{note.get('category') or 'sem categoria'}]"
        f"{' (' + ', '.join(flags) + ')' if flags else ''}\n"
        f"criada {times.format_ms(note.get('createdTime'))} · "
        f"atualizada {times.format_ms(note.get('updatedTime'))} · "
        f"uuid={note.get('uuid')}"
    )
    return f"{header}\n\n{body}"


@mcp.tool()
def note_create(
    title: str,
    content: str = "",
    category: str = "",
    pinned: bool = False,
    note_format: str = "text",
) -> str:
    """Create a note in the shared Jotter store.

    The note is pushed into the hub's stream and shows up in Jotter on the next
    sync of any device. It is a new note, never an edit of an existing one.

    Args:
        title: the note title, as the user would write it.
        content: the body, plain text.
        category: optional category; an existing one keeps the sidebar tidy.
        pinned: pin it to the top of the list.
        note_format: "text" or "markdown", matching the Jotter note format.
    """
    clean_title = (title or "").strip()
    if not clean_title:
        return "não criei a nota: falta o título"

    now = times.now_ms()
    clean_category = (category or "").strip()
    note = {
        "uuid": str(uuidlib.uuid4()),
        "title": clean_title,
        "content": content or "",
        "category": clean_category,
        "createdTime": now,
        "updatedTime": now,
        "isPinned": bool(pinned),
        "isLocked": False,
        "isTrashed": False,
        "isEncrypted": False,
        "format": (note_format or "text").strip() or "text",
    }
    try:
        with _client() as hub:
            result = hub.sync(
                notes=[note],
                cursor=hub.notes_cursor(),
                # A category the hub does not know would leave the note in a
                # bucket the Jotter sidebar never draws.
                categories=[clean_category] if clean_category else [],
            )
    except (ConfigError, HubError) as exc:
        return f"não criei a nota: {exc}"

    return (
        f"nota criada: {clean_title!r} (uuid={note['uuid']})\n"
        "ela aparece no Jotter no próximo sync do aparelho."
        f"{_skew_warning(result.get('serverTime'))}"
    )


@mcp.tool()
def agenda_list(start: str = "", end: str = "", limit: int = 20) -> str:
    """List agenda events in a time window, oldest first.

    Defaults to the next 30 days from today. Pass ``start``/``end`` (ISO 8601
    or epoch ms) for anything else, e.g. "o que tenho amanhã".

    Args:
        start: beginning of the window; today's midnight when empty.
        end: end of the window; 30 days after ``start`` when empty.
        limit: maximum events to return.
    """
    try:
        window_start = (
            times.to_epoch_ms(start, "start") if start
            else times.day_start_ms(times.now_ms())
        )
        window_end = (
            times.to_epoch_ms(end, "end")
            if end
            else times.add_days(window_start, 30)
        )
    except ValueError as exc:
        return f"parâmetro inválido: {exc}"

    try:
        with _client() as hub:
            events = hub.agenda_events()
    except (ConfigError, HubError) as exc:
        return f"Atena Hub indisponível: {exc}"

    inside = [
        event
        for event in events
        if window_start <= int(event.get("startTime") or 0) <= window_end
        or (
            int(event.get("startTime") or 0) < window_start
            and int(event.get("endTime") or 0) > window_start
        )
    ]
    inside.sort(key=lambda event: int(event.get("startTime") or 0))
    if not inside:
        return (
            f"nenhum evento entre {times.format_ms(window_start)} e "
            f"{times.format_ms(window_end)}"
        )

    shown = inside[: max(1, int(limit))]
    header = (
        f"{len(inside)} evento(s) entre {times.format_ms(window_start)} e "
        f"{times.format_ms(window_end)}"
        + (f" — mostrando {len(shown)}" if len(shown) < len(inside) else "")
        + ":"
    )
    return "\n".join([header, *(_event_line(event) for event in shown)])


@mcp.tool()
def agenda_create(
    title: str,
    start: str,
    end: str = "",
    all_day: bool = False,
    location: str = "",
    description: str = "",
) -> str:
    """Create one agenda event.

    Args:
        title: what the event is called.
        start: ISO 8601 ("2026-12-10T15:00") or epoch ms.
        end: end time; one hour after ``start`` when empty.
        all_day: a whole day; the hub expects local midnight to local midnight.
        location: optional place.
        description: optional notes for the event.
    """
    clean_title = (title or "").strip()
    if not clean_title:
        return "não criei o evento: falta o título"
    if not (start or "").strip():
        return "não criei o evento: falta o horário de início"

    try:
        start_ms = times.to_epoch_ms(start, "start")
        if all_day:
            start_ms, end_ms = times.all_day_span(start_ms)
        else:
            end_ms = (
                times.to_epoch_ms(end, "end") if end else start_ms + 60 * MINUTE_MS
            )
    except ValueError as exc:
        return f"não criei o evento: {exc}"

    if end_ms <= start_ms:
        return (
            "não criei o evento: o fim "
            f"({times.format_ms(end_ms)}) não é depois do início "
            f"({times.format_ms(start_ms)})"
        )

    now = times.now_ms()
    event = {
        "uuid": str(uuidlib.uuid4()),
        "title": clean_title,
        "description": description or "",
        "location": location or "",
        "startTime": start_ms,
        "endTime": end_ms,
        "allDay": bool(all_day),
        "color": "",
        "createdTime": now,
        "updatedTime": now,
    }
    try:
        with _client() as hub:
            result = hub.agenda(events=[event], cursor=0)
    except (ConfigError, HubError) as exc:
        return f"não criei o evento: {exc}"

    return (
        f"evento criado: {clean_title!r} em {times.format_ms(start_ms)} "
        f"(uuid={event['uuid']})\n"
        "ele aparece na Agenda no próximo sync do aparelho."
        f"{_skew_warning(result.get('serverTime'))}"
    )


@mcp.tool()
def agenda_update(
    uuid: str,
    title: str = "",
    start: str = "",
    end: str = "",
    all_day: bool | None = None,
    location: str = "",
    description: str = "",
) -> str:
    """Change one existing event, addressed by uuid.

    Only the arguments you pass are changed: the event is pulled from the hub,
    merged and pushed back with a fresh ``updatedTime``, so a move to another
    hour does not wipe the description. Deleting is not exposed here — remove
    it in the Agenda app, where it is undoable.

    Args:
        uuid: the event uuid shown by ``agenda_list``.
        title: new title.
        start: new start (ISO 8601 or epoch ms).
        end: new end; with ``start`` alone the duration is kept.
        all_day: turn the whole-day flag on or off.
        location: new place (empty leaves the current one).
        description: new description (empty leaves the current one).
    """
    identifier = (uuid or "").strip()
    if not identifier:
        return "informe o uuid do evento (o agenda_list devolve)"

    try:
        with _client() as hub:
            events = hub.agenda_events()
            found = next(
                (event for event in events if event.get("uuid") == identifier), None
            )
            if found is None:
                return (
                    f"não encontrei o evento {identifier} no hub — ele pode ter "
                    "sido apagado; o agenda_list mostra os que existem"
                )

            merged = dict(found)
            if title.strip():
                merged["title"] = title.strip()
            if location.strip():
                merged["location"] = location.strip()
            if description.strip():
                merged["description"] = description.strip()
            if all_day is not None:
                merged["allDay"] = bool(all_day)

            old_start = int(found.get("startTime") or 0)
            old_end = int(found.get("endTime") or 0)
            if start.strip():
                new_start = times.to_epoch_ms(start, "start")
                if end.strip():
                    new_end = times.to_epoch_ms(end, "end")
                else:
                    new_end = new_start + max(old_end - old_start, MINUTE_MS)
                merged["startTime"], merged["endTime"] = new_start, new_end
            elif end.strip():
                merged["endTime"] = times.to_epoch_ms(end, "end")

            if merged.get("allDay"):
                span_start, span_end = times.all_day_span(
                    int(merged.get("startTime") or times.now_ms())
                )
                merged["startTime"], merged["endTime"] = span_start, span_end

            if int(merged.get("endTime") or 0) <= int(merged.get("startTime") or 0):
                return (
                    "não alterei o evento: o fim ficaria antes do início — "
                    "informe um horário válido"
                )

            merged["updatedTime"] = times.now_ms()
            result = hub.agenda(events=[merged], cursor=0)
    except ValueError as exc:
        return f"não alterei o evento: {exc}"
    except (ConfigError, HubError) as exc:
        return f"não alterei o evento: {exc}"

    return (
        f"evento atualizado: {merged.get('title')!r} agora em "
        f"{times.format_ms(merged.get('startTime'))} (uuid={identifier})"
        f"{_skew_warning(result.get('serverTime'))}"
    )


# ---------------------------------------------------------------------------
# PC tools (signed commands over the hub relay)
# ---------------------------------------------------------------------------
@mcp.tool()
def pc_status() -> str:
    """Check the PC: on, how long, memory, disk, address, commands allowed.

    Use it when the user asks whether the computer is on, before asking it to
    show anything, or when a `pc_notify` failed and the reason is not obvious.
    """
    try:
        with _pc() as pc:
            answer = pc.status()
    except ConfigError as exc:
        return f"PC não configurado: {exc}"
    except (PcError, HubError) as exc:
        return f"PC indisponível: {exc}"

    if not answer.ok:
        return f"o PC recusou o status: {answer.error or 'sem motivo informado'}"

    data = answer.data
    name = data.get("deviceName") or pc.device_id
    host = data.get("hostname") or "?"
    system = " ".join(
        str(part)
        for part in (data.get("os"), data.get("osVersion"), data.get("arch"))
        if part
    )
    user = data.get("user") or "?"
    memory = (
        f"{_gib(data.get('memoryFreeBytes'))} livres de "
        f"{_gib(data.get('memoryTotalBytes'))}"
        if data.get("memoryTotalBytes")
        else "—"
    )
    commands = (
        "habilitados"
        if data.get("commandsEnabled")
        else "desligados no PC (falta ~/.config/atena-sync/commands.pub)"
    )
    lines = [
        f"PC {name} no ar ({host})",
        f"sistema: {system or '—'} · usuário {user}",
        f"ligado há {_uptime(data.get('uptimeSeconds'))}"
        + (
            f" · carga {data.get('loadAverage1'):.2f}".replace(".", ",")
            if isinstance(data.get("loadAverage1"), (int, float))
            else ""
        ),
        f"memória: {memory}",
        f"disco dos dados: {_gib(data.get('dataDirFreeBytes'))} livres",
        f"rede: {data.get('lanIp') or 'sem endereço LAN'}",
        f"comandos: {commands}",
    ]
    return "\n".join(lines)


@mcp.tool()
def pc_notify(title: str, body: str = "", urgency: str = "normal") -> str:
    """Show a desktop notification on the PC.

    Use it to deliver something the user asked for on the computer screen —
    an address, a reminder, the result of a lookup — instead of reading it out
    twice.

    Args:
        title: the bold first line.
        body: the text under it.
        urgency: "low", "normal" or "critical", as the desktop understands it.
    """
    clean_title = (title or "").strip()
    if not clean_title:
        return "não notifiquei o PC: falta o título"
    try:
        with _pc() as pc:
            answer = pc.notify(clean_title, body or "", urgency)
    except ConfigError as exc:
        return f"PC não configurado: {exc}"
    except (PcError, HubError) as exc:
        return f"não notifiquei o PC: {exc}"

    if not answer.ok:
        return f"não notifiquei o PC: {answer.error or 'sem motivo informado'}"
    return f"notificação enviada ao PC: {clean_title!r}"


# ---------------------------------------------------------------------------
# entry point
# ---------------------------------------------------------------------------
_USAGE = """atena-mcp — ponte MCP entre o Jarvis e o Atena Hub

  atena-mcp              inicia o servidor (stdio, o que o Jarvis chama)
  atena-mcp --gen-keys   cria o par Ed25519 dos comandos ao PC
  atena-mcp --check      confere configuração e conexão com o hub
  atena-mcp --version    mostra a versão
"""


def _gen_keys() -> int:
    try:
        key_file, pub_file, created = sign.generate()
        private = sign.load_private(key_file)
    except sign.SigningError as exc:
        print(f"chave: {exc}")
        return 1

    print(f"chave privada: {key_file} {'(criada agora)' if created else '(já existia)'}")
    print(f"chave pública: {pub_file}")
    print()
    print("Copie o bloco abaixo para o PC, em ~/.config/atena-sync/commands.pub:")
    print()
    print(sign.public_pem(private).decode("ascii").rstrip())
    print()
    print(
        "Depois, no config.toml deste lado, aponte o PC:\n"
        "  [pc]\n"
        "  device_id = \"<id do atena-sync do PC>\""
    )
    return 0


def _self_check() -> int:
    print(f"config: {config_path()}")
    try:
        config = load_config()
    except ConfigError as exc:
        print(f"config: {exc}")
        return 2

    print(f"hub: {config.host}")
    print(f"token: definido ({len(config.token)} caracteres, não exibido)")
    try:
        with Hub(config) as hub:
            tools = hub.tools()
            stats = hub.stats()
    except HubError as exc:
        print(f"conexão: {exc}")
        return 1

    hosted = ", ".join(str(item.get("name") or item.get("id")) for item in tools.get("tools") or [])
    print(f"conexão: ok — notas {stats.get('notes', 0)}, cursor {stats.get('cursor', 0)}")
    print(f"ferramentas: {hosted or 'nenhuma'}")
    return _self_check_pc(config)


def _self_check_pc(config) -> int:
    """Report the PC lane; a PC that is off does not fail the hub check."""
    if config.pc is None:
        print("pc: sem [pc].device_id — os comandos ao PC ficam desligados")
        return 0

    print(f"pc: {config.pc.device_id} (resposta em {config.pc.reply_to}.relay)")
    try:
        sign.load_private(config.pc.key_file)
    except sign.SigningError as exc:
        print(f"pc chave: {exc}")
        return 1
    print(f"pc chave: {config.pc.key_file or sign.default_key_file()}")

    # The daemon polls its inbox every 5 s on Wi-Fi (30 s on cellular), so a
    # command can legitimately sit in the queue that long. A check tighter than
    # one poll interval reports a false failure.
    try:
        with Hub(config) as hub:
            answer = Pc(hub, config.pc).status(timeout=15.0)
    except (PcError, HubError) as exc:
        print(f"pc conexão: {exc}")
        return 1

    if not answer.ok:
        print(f"pc conexão: o PC recusou — {answer.error or 'sem motivo'}")
        return 1
    name = answer.data.get("deviceName") or config.pc.device_id
    print(f"pc conexão: ok — {name} ligado há {_uptime(answer.data.get('uptimeSeconds'))}")
    return 0


def main(argv: list[str] | None = None) -> int:
    args = list(sys.argv[1:] if argv is None else argv)

    if "--version" in args:
        from . import __version__

        print(f"atena-mcp {__version__}")
        return 0
    if "--gen-keys" in args:
        return _gen_keys()
    if "--check" in args:
        return _self_check()
    if args and args[0] in {"-h", "--help"}:
        print(_USAGE, end="")
        return 0
    if args:
        print(f"argumento desconhecido: {args[0]}\n\n{_USAGE}", file=sys.stderr)
        return 2

    mcp.run()
    return 0


if __name__ == "__main__":  # pragma: no cover
    raise SystemExit(main())
