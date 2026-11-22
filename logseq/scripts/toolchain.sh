#!/usr/bin/env bash
#
# Instala a toolchain que o build do Logseq exige, sem root.
#
# O CI do upstream fixa Node 24 (a 26 não é homologada), Clojure 1.12.4.1618 e
# babashka 1.12.215. Tudo fica isolado em ~/.local/opt/atena-logseq-toolchain
# para não mexer no Node do sistema.
#
#   ./scripts/toolchain.sh            instala o que falta (idempotente)
#   ./scripts/toolchain.sh --check    só confere, não altera nada
#
set -euo pipefail

NODE_VERSION="24.22.3"
CLOJURE_VERSION="1.12.4.1618"
BB_VERSION="1.12.215"
PNPM_VERSION="10.33.0"

TC_HOME="${ATENA_LOGSEQ_TOOLCHAIN:-$HOME/.local/opt/atena-logseq-toolchain}"
NODE_BIN="$TC_HOME/node/bin/node"
CLOJURE_BIN="$TC_HOME/clojure/bin/clojure"
BB_BIN="$TC_HOME/bb"
PNPM_BIN="$TC_HOME/pnpm/node_modules/.bin/pnpm"

MODE="install"
for arg in "$@"; do
    case "$arg" in
        --check) MODE="check" ;;
        -h|--help) sed -n '2,12p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) echo "opção desconhecida: $arg (use --help)" >&2; exit 1 ;;
    esac
done

step() { printf '\n==> %s\n' "$*"; }
ok()   { printf '    ✓ %s\n' "$*"; }
warn() { printf 'aviso: %s\n' "$*" >&2; }
die()  { printf 'erro: %s\n' "$*" >&2; exit 1; }

require_tools() {
    local tool
    for tool in curl tar xz; do
        command -v "$tool" >/dev/null 2>&1 || die "'$tool' é necessário para baixar a toolchain"
    done
}

check_arch() {
    case "$(uname -m)" in
        x86_64|amd64) ;;
        *) die "toolchain homologada só em x86_64 (detectei: $(uname -m))" ;;
    esac
}

install_node() {
    [[ -x "$NODE_BIN" ]] && { ok "node $("$NODE_BIN" --version)"; return 0; }
    step "node $NODE_VERSION"
    local tmp archive name
    tmp="$(mktemp -d)"
    name="node-v$NODE_VERSION-linux-x64"
    archive="$tmp/$name.tar.xz"
    curl -fsSL -o "$archive" "https://nodejs.org/dist/v$NODE_VERSION/$name.tar.xz"
    curl -fsSL -o "$tmp/SHASUMS256.txt" "https://nodejs.org/dist/v$NODE_VERSION/SHASUMS256.txt"
    # LC_ALL=C: em pt-BR o sha256sum escreve "SUCESSO", não "OK".
    ( cd "$tmp" && LC_ALL=C grep " $name.tar.xz\$" SHASUMS256.txt | sha256sum -c - >/dev/null ) \
        || die "checksum do node não confere"
    tar -xJf "$archive" -C "$tmp"
    rm -rf "$TC_HOME/node"
    mkdir -p "$TC_HOME"
    mv "$tmp/$name" "$TC_HOME/node"
    rm -rf "$tmp"
    ok "node $("$NODE_BIN" --version)"
}

install_clojure() {
    [[ -x "$CLOJURE_BIN" ]] && { ok "clojure $CLOJURE_VERSION"; return 0; }
    step "clojure $CLOJURE_VERSION"
    local tmp installer
    tmp="$(mktemp -d)"
    installer="$tmp/linux-install-$CLOJURE_VERSION.sh"
    curl -fsSL -o "$installer" "https://download.clojure.org/install/linux-install-$CLOJURE_VERSION.sh"
    chmod +x "$installer"
    # O instalador oficial compara a saída do sha256sum com "OK"; sob pt-BR ele
    # falha sem explicar. LC_ALL=C resolve.
    ( cd "$tmp" && LC_ALL=C "$installer" --prefix "$TC_HOME/clojure" >/dev/null )
    rm -rf "$tmp"
    ok "clojure $CLOJURE_VERSION"
}

install_bb() {
    [[ -x "$BB_BIN" ]] && { ok "babashka $("$BB_BIN" --version)"; return 0; }
    step "babashka $BB_VERSION"
    local tmp archive
    tmp="$(mktemp -d)"
    archive="$tmp/bb.tar.gz"
    curl -fsSL -o "$archive" \
        "https://github.com/babashka/babashka/releases/download/v$BB_VERSION/babashka-$BB_VERSION-linux-amd64.tar.gz"
    tar -xzf "$archive" -C "$tmp"
    mkdir -p "$TC_HOME"
    install -m 0755 "$tmp/bb" "$BB_BIN"
    rm -rf "$tmp"
    ok "babashka $("$BB_BIN" --version)"
}

install_pnpm() {
    local current=""
    [[ -x "$PNPM_BIN" ]] && current="$("$PNPM_BIN" --version 2>/dev/null || true)"
    [[ "$current" = "$PNPM_VERSION" ]] && { ok "pnpm $current"; return 0; }
    step "pnpm $PNPM_VERSION"
    # Pinado: o pnpm do sistema pode não conseguir usar a versão do
    # packageManager e cair numa 12.x, que quebra o empacotamento do Electron
    # (o electron-builder não enxerga as dependências desktop).
    [[ -x "$TC_HOME/node/bin/npm" ]] || die "node não instalado; rode sem --check antes"
    "$TC_HOME/node/bin/npm" install --prefix "$TC_HOME/pnpm" --no-fund --no-audit \
        "pnpm@$PNPM_VERSION" >/dev/null
    ok "pnpm $("$PNPM_BIN" --version)"
}

check() {
    local rc=0
    if [[ -x "$NODE_BIN" ]]; then ok "node $("$NODE_BIN" --version)"; else warn "node ausente"; rc=1; fi
    if [[ -x "$PNPM_BIN" && "$("$PNPM_BIN" --version 2>/dev/null)" = "$PNPM_VERSION" ]]; then
        ok "pnpm $PNPM_VERSION"
    else
        warn "pnpm $PNPM_VERSION ausente (o do sistema pode não servir)"
        rc=1
    fi
    if [[ -x "$CLOJURE_BIN" ]]; then ok "clojure $CLOJURE_VERSION"; else warn "clojure ausente"; rc=1; fi
    if [[ -x "$BB_BIN" ]]; then ok "babashka $("$BB_BIN" --version)"; else warn "babashka ausente"; rc=1; fi
    printf '\n    toolchain em %s\n' "$TC_HOME"
    return "$rc"
}

main() {
    if [[ "$MODE" = "check" ]]; then
        check
        return 0
    fi
    require_tools
    check_arch
    install_node
    install_pnpm
    install_clojure
    install_bb
    printf '\n    use no build: export PATH="%s/node/bin:%s/pnpm/node_modules/.bin:%s/clojure/bin:%s:$PATH"\n' \
        "$TC_HOME" "$TC_HOME" "$TC_HOME" "$TC_HOME"
}

main
