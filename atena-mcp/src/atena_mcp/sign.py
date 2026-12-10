"""The Ed25519 key behind the commands the PC executes.

Signing happens here, on the server; verification happens on the PC, which only
holds the public half. That split is the whole point: the hub token is enough
to *fill* a relay queue, but the PC drops any frame whose signature it cannot
check, so a leaked token never becomes code execution on the desktop.

Wire format, one string because the signature covers the exact bytes:

    payload = "<base64(signature)>." + <compact JSON>

The private key stays at ``$XDG_CONFIG_HOME/atena-mcp/commands.key`` (0600).
The public key is written next to it and the operator copies it to the PC as
``~/.config/atena-sync/commands.pub`` — the only file `atena-sync` trusts.
"""

from __future__ import annotations

import base64
import os
from pathlib import Path

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

from .config import config_path


class SigningError(RuntimeError):
    """A key that is missing, unreadable or not Ed25519."""


def default_key_file() -> Path:
    """``$XDG_CONFIG_HOME/atena-mcp/commands.key``, overridable for tests."""
    override = (os.environ.get("ATENA_MCP_KEY_FILE") or "").strip()
    if override:
        return Path(override).expanduser()
    return config_path().parent / "commands.key"


def default_pub_file() -> Path:
    """The public half, ``commands.pub`` beside ``commands.key``."""
    return default_key_file().with_suffix(".pub")


def generate(key_file: Path | None = None) -> tuple[Path, Path, bool]:
    """Create the pair when absent. Returns ``(key, pub, created)``.

    Never overwrites: replacing the key would silently break every PC that
    already trusts the old public half.
    """
    key_path = key_file or default_key_file()
    pub_path = key_path.with_suffix(".pub")
    if key_path.is_file():
        return key_path, pub_path, False

    private = Ed25519PrivateKey.generate()
    key_pem = private.private_bytes(
        encoding=serialization.Encoding.PEM,
        format=serialization.PrivateFormat.PKCS8,
        encryption_algorithm=serialization.NoEncryption(),
    )
    try:
        key_path.parent.mkdir(parents=True, exist_ok=True)
        key_path.write_bytes(key_pem)
        # 0600 from the first byte: the file briefly exists with the creating
        # umask otherwise, and this is the one secret in the directory.
        key_path.chmod(0o600)
        pub_path.write_bytes(public_pem(private))
    except OSError as exc:
        raise SigningError(f"não consegui gravar a chave em {key_path}: {exc}") from None
    return key_path, pub_path, True


def load_private(key_file: Path | None = None) -> Ed25519PrivateKey:
    """Read the private key, or refuse with the path that should hold it."""
    path = key_file or default_key_file()
    if not path.is_file():
        raise SigningError(
            f"falta a chave de assinatura em {path} — rode `atena-mcp --gen-keys`"
        )
    try:
        key = serialization.load_pem_private_key(path.read_bytes(), password=None)
    except (OSError, ValueError, TypeError) as exc:
        raise SigningError(f"não consegui ler a chave privada em {path}: {exc}") from None
    if not isinstance(key, Ed25519PrivateKey):
        raise SigningError(
            f"{path} não é uma chave Ed25519 — rode `atena-mcp --gen-keys` depois "
            "de mover o arquivo atual"
        )
    return key


def public_pem(private: Ed25519PrivateKey) -> bytes:
    """SubjectPublicKeyInfo PEM — what `atena-sync` reads and OpenSSL prints."""
    return private.public_key().public_bytes(
        encoding=serialization.Encoding.PEM,
        format=serialization.PublicFormat.SubjectPublicKeyInfo,
    )


def sign_payload(body: bytes, private: Ed25519PrivateKey) -> str:
    """``<base64(sig)>.<body>``, the exact string the PC receives."""
    signature = base64.b64encode(private.sign(body)).decode("ascii")
    return f"{signature}.{body.decode('utf-8')}"
