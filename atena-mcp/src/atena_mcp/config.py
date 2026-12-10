"""Where the hub lives and how we authenticate against it.

Environment first, file second. The pod gets both values from the Kubernetes
Secret, and has no useful config file (``$HOME`` is inside the data volume);
the desktop is the opposite, and prefers the token outside ``mcp.json`` so the
file that gets copied around never carries a credential.

    ATENA_HUB_URL            http(s)://host:port   — no /api/v1 suffix
    ATENA_HUB_TOKEN          the hub token         — required
    ATENA_MCP_DEVICE_ID      bookkeeping id        — default "jarvis"
    ATENA_MCP_DEVICE_NAME    human name            — default "Jarvis"

The PC to command (section ``[pc]``, optional — without it the `pc_*` tools
say what is missing instead of guessing a device):

    ATENA_MCP_PC_DEVICE      relay id of the PC    — e.g. "xx_home"
    ATENA_MCP_PC_REPLY_TO    our own reply inbox   — default "jarvis-mcp"
    ATENA_MCP_PC_TIMEOUT     seconds to wait       — default 25
    ATENA_MCP_PC_KEY         signing key           — default commands.key

Both sections live in ``$XDG_CONFIG_HOME/atena-mcp/config.toml``
(``~/.config/...`` by default).
"""

from __future__ import annotations

import os
import re
import tomllib
from dataclasses import dataclass
from pathlib import Path
from urllib.parse import urlparse

DEFAULT_DEVICE_ID = "jarvis"
DEFAULT_DEVICE_NAME = "Jarvis"
DEFAULT_PC_REPLY_TO = "jarvis-mcp"
DEFAULT_PC_TIMEOUT_SECONDS = 25.0

# The hub's rule for device ids (``ATENA_ID`` there). Checking it here turns a
# 400 from the hub into a message that names the line to edit.
_DEVICE_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}")


class ConfigError(RuntimeError):
    """Raised with a message that names the exact value to fix."""


@dataclass(frozen=True)
class PcConfig:
    """The desktop this bridge may command, and where its answers arrive."""

    device_id: str
    reply_to: str = DEFAULT_PC_REPLY_TO
    timeout_seconds: float = DEFAULT_PC_TIMEOUT_SECONDS
    key_file: Path | None = None


@dataclass(frozen=True)
class Config:
    """Everything the HTTP client needs. Never logged as a whole."""

    url: str
    token: str
    device_id: str = DEFAULT_DEVICE_ID
    device_name: str = DEFAULT_DEVICE_NAME
    pc: PcConfig | None = None

    @property
    def host(self) -> str:
        """``scheme://host:port`` — safe to print, never includes the token."""
        return self.url


def config_path() -> Path:
    """Resolve the per-user config file, honouring ``XDG_CONFIG_HOME``."""
    base = os.environ.get("XDG_CONFIG_HOME")
    root = Path(base) if base else Path.home() / ".config"
    return root / "atena-mcp" / "config.toml"


def _read_file(path: Path) -> dict:
    if not path.is_file():
        return {}
    try:
        with path.open("rb") as handle:
            return tomllib.load(handle)
    except (OSError, tomllib.TOMLDecodeError) as exc:
        raise ConfigError(f"não consegui ler {path}: {exc}") from None


def _env(name: str) -> str:
    return (os.environ.get(name) or "").strip()


def _normalise_url(raw: str) -> str:
    url = raw.strip().rstrip("/")
    parsed = urlparse(url)
    if parsed.scheme not in {"http", "https"} or not parsed.netloc:
        raise ConfigError(
            f"ATENA_HUB_URL inválida ({raw!r}): use o endereço base, "
            "ex.: http://192.168.1.10:8080"
        )
    return url


def load_config() -> Config:
    """Read the environment, fall back to the file, validate what came back."""
    path = config_path()
    # The file is read even when the environment has the hub values: `[pc]` has
    # no env equivalent in the pod, where the hub comes from the Secret.
    data = _read_file(path)
    hub_section = data.get("hub", {})
    if not isinstance(hub_section, dict):
        raise ConfigError(f"[hub] em {path} precisa ser uma tabela TOML")
    pc_section = data.get("pc", {})
    if not isinstance(pc_section, dict):
        raise ConfigError(f"[pc] em {path} precisa ser uma tabela TOML")

    def pick(env_name: str, key: str, section: dict = hub_section) -> str:
        return _env(env_name) or str(section.get(key) or "").strip()

    url = pick("ATENA_HUB_URL", "url")
    token = pick("ATENA_HUB_TOKEN", "token")

    if not url:
        raise ConfigError(
            "falta a URL do hub: defina ATENA_HUB_URL ou [hub].url em "
            f"{path}"
        )
    if not token or token.lower().startswith(("cole", "troque", "your")):
        raise ConfigError(
            "falta o token do hub: defina ATENA_HUB_TOKEN ou [hub].token em "
            f"{path} (o token aparece no log do container do hub)"
        )

    return Config(
        url=_normalise_url(url),
        token=token,
        device_id=pick("ATENA_MCP_DEVICE_ID", "device_id") or DEFAULT_DEVICE_ID,
        device_name=pick("ATENA_MCP_DEVICE_NAME", "device_name")
        or DEFAULT_DEVICE_NAME,
        pc=_pc_config(pick, pc_section, path),
    )


def _pc_config(pick, section: dict, path: Path) -> PcConfig | None:
    """Build ``[pc]``, or ``None`` when the feature was never configured."""
    device_id = pick("ATENA_MCP_PC_DEVICE", "device_id", section)
    if not device_id:
        return None
    if not _DEVICE_ID.fullmatch(device_id):
        raise ConfigError(
            f"[pc].device_id inválido ({device_id!r}): use letras, números, "
            "'.', '_' ou '-', começando por letra ou número"
        )

    raw_timeout = pick("ATENA_MCP_PC_TIMEOUT", "timeout_seconds", section)
    timeout = DEFAULT_PC_TIMEOUT_SECONDS
    if raw_timeout:
        try:
            timeout = float(raw_timeout)
        except ValueError:
            raise ConfigError(
                f"[pc].timeout_seconds inválido ({raw_timeout!r}): use segundos, "
                "ex.: 25"
            ) from None
        if timeout <= 0:
            raise ConfigError("[pc].timeout_seconds precisa ser maior que zero")

    key = pick("ATENA_MCP_PC_KEY", "key_file", section)
    return PcConfig(
        device_id=device_id,
        reply_to=pick("ATENA_MCP_PC_REPLY_TO", "reply_to", section)
        or DEFAULT_PC_REPLY_TO,
        timeout_seconds=timeout,
        key_file=Path(key).expanduser() if key else None,
    )
