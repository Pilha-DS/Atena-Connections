"""Where the hub lives and how we authenticate against it.

Environment first, file second. The pod gets both values from the Kubernetes
Secret, and has no useful config file (``$HOME`` is inside the data volume);
the desktop is the opposite, and prefers the token outside ``mcp.json`` so the
file that gets copied around never carries a credential.

    ATENA_HUB_URL         http(s)://host:port   — no /api/v1 suffix
    ATENA_HUB_TOKEN       the hub token         — required
    ATENA_MCP_DEVICE_ID   bookkeeping id        — default "jarvis"
    ATENA_MCP_DEVICE_NAME human name            — default "Jarvis"

The file mirrors the same fields, section ``[hub]``, at
``$XDG_CONFIG_HOME/atena-mcp/config.toml`` (``~/.config/...`` by default).
"""

from __future__ import annotations

import os
import tomllib
from dataclasses import dataclass
from pathlib import Path
from urllib.parse import urlparse

DEFAULT_DEVICE_ID = "jarvis"
DEFAULT_DEVICE_NAME = "Jarvis"


class ConfigError(RuntimeError):
    """Raised with a message that names the exact value to fix."""


@dataclass(frozen=True)
class Config:
    """Everything the HTTP client needs. Never logged as a whole."""

    url: str
    token: str
    device_id: str = DEFAULT_DEVICE_ID
    device_name: str = DEFAULT_DEVICE_NAME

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
    hub_section: dict = {}
    if not (_env("ATENA_HUB_URL") and _env("ATENA_HUB_TOKEN")):
        data = _read_file(path)
        hub_section = data.get("hub", {})
        if not isinstance(hub_section, dict):
            raise ConfigError(f"[hub] em {path} precisa ser uma tabela TOML")

    def pick(env_name: str, key: str) -> str:
        return _env(env_name) or str(hub_section.get(key) or "").strip()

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
    )
