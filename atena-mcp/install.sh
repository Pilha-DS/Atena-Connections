#!/usr/bin/env bash
#
# Instalador do atena-mcp — a ponte MCP que dá ao Jarvis as notas e a agenda do
# Atena Hub. Escreve só em $HOME (~/.local e ~/.config), nunca usa root.
#
#   ./install.sh                 instala/atualiza no venv próprio e cria o atalho
#   ./install.sh --check         confere o que existe e testa a conexão com o hub
#   ./install.sh --uninstall     remove o atalho e o venv; preserva o config
#   ./install.sh --uninstall --purge   remove também o config (token vai junto)
#
set -euo pipefail

ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
DATA_HOME="${XDG_DATA_HOME:-$HOME/.local/share}"
CONFIG_HOME="${XDG_CONFIG_HOME:-$HOME/.config}"
APP_HOME="${ATENA_MCP_HOME:-$DATA_HOME/atena-mcp}"
VENV="$APP_HOME/venv"
BIN_DIR="${XDG_BIN_HOME:-$HOME/.local/bin}"
LINK="$BIN_DIR/atena-mcp"
CONFIG_DIR="$CONFIG_HOME/atena-mcp"
CONFIG="$CONFIG_DIR/config.toml"
PYTHON="${ATENA_MCP_PYTHON:-python3}"

step() { printf '==> %s\n' "$1"; }
ok()   { printf '  ok  %s\n' "$1"; }
note() { printf '  ..  %s\n' "$1"; }
fail() { printf '  !!  %s\n' "$1" >&2; }

usage() {
    cat <<'EOF'
atena-mcp — instalação

  ./install.sh                        instala ou atualiza (idempotente)
  ./install.sh --check                confere arquivos e testa o hub
  ./install.sh --uninstall            remove atalho e venv, preserva o config
  ./install.sh --uninstall --purge    remove também o config (e o token)
  ./install.sh --help                 esta ajuda

Variáveis:
  ATENA_MCP_HOME    onde ficam venv e versões (padrão ~/.local/share/atena-mcp)
  ATENA_MCP_PYTHON  interpretador usado para criar o venv (padrão python3)
EOF
}

python_ok() {
    if ! command -v "$PYTHON" >/dev/null 2>&1; then
        fail "não encontrei '$PYTHON' no PATH"
        return 1
    fi
    if ! "$PYTHON" -c 'import sys; raise SystemExit(0 if sys.version_info >= (3, 11) else 1)'; then
        fail "o atena-mcp precisa de Python 3.11 ou mais novo ('$PYTHON' é mais antigo)"
        return 1
    fi
    # Debian e Ubuntu separam o ensurepip do interpretador: sem o pacote, criar
    # venv falha com "ensurepip is not available", que não diz o que instalar.
    if ! "$PYTHON" -c 'import ensurepip' >/dev/null 2>&1; then
        fail "este Python não traz o módulo 'venv' completo"
        note "no Debian/Ubuntu: sudo apt install python3-venv"
        note "no RHEL/Fedora:   sudo dnf install python3-libs"
        return 1
    fi
    return 0
}

write_config_skeleton() {
    if [[ -f "$CONFIG" ]]; then
        ok "config já existe: $CONFIG"
        return 0
    fi
    mkdir -p "$CONFIG_DIR"
    cat >"$CONFIG" <<'EOF'
# atena-mcp — credenciais do Atena Hub.
#
# O token aparece no log do container do hub, na primeira subida:
#   cd atena-hub && docker compose logs atena-hub | grep -A2 "hub token"
#
# Este arquivo guarda um segredo: mantenha em 600 e fora de qualquer backup
# que você compartilhe. Para não ter token em arquivo, use as variáveis
# ATENA_HUB_URL e ATENA_HUB_TOKEN no lugar destes valores.

[hub]
# Endereço base do hub, sem /api/v1. Ajuste a porta se o compose usa outra
# (a 8080 é disputada por phpMyAdmin e outros dev servers).
url = "http://127.0.0.1:8080"
token = "COLE_O_TOKEN_AQUI"

# Como o hub chama este cliente na lista de dispositivos.
# device_id = "jarvis"
# device_name = "Jarvis"

# O PC que este Jarvis pode comandar (ferramentas pc_status e pc_notify).
# O device_id é o mesmo que o atena-sync mostra no PC; sem esta seção as
# ferramentas pc_* só dizem que falta configurar.
#
# Antes de preencher, rode uma vez: atena-mcp --gen-keys
# Ele cria commands.key/commands.pub (aqui em atena-mcp) e imprime a chave
# pública para copiar no PC, em ~/.config/atena-sync/commands.pub.
#
# [pc]
# device_id = "xx_home"
# reply_to = "jarvis-mcp"
# timeout_seconds = 25
EOF
    chmod 600 "$CONFIG"
    ok "config criado: $CONFIG (chmod 600)"
}

print_mcp_snippet() {
    cat <<EOF

Cole este bloco dentro de "mcpServers" no mcp.json do Jarvis:

    "atena-hub": {
      "command": "$LINK",
      "args": [],
      "enabled": true,
      "description": "Notas e agenda do Atena Hub"
    }

Desktop: ~/.local/share/dodaios/app/mcp.json (ou o mcp.json do projeto).
Servidor (pod): /app/data/mcp.json — veja deploy/README.md.
O comando acima usa o atalho em $LINK; confira que esse diretório está no PATH
do processo do Jarvis ou use o caminho absoluto, que já está correto.
EOF
}

write_launcher() {
    # Um wrapper de verdade, não um symlink: o Jarvis exporta PYTHONPATH (o do
    # app dele) e o processo filho herda. Como PYTHONPATH é global e este venv
    # tem interpretador próprio, herdar aquilo faz o `import mcp` achar o
    # pacote do app — compilado para outro Python — e quebrar antes de começar.
    # Escreve em arquivo temporário e substitui: `cat >` num symlink
    # escreveria através dele, sobrescrevendo o binário do venv.
    local tmp="$LINK.tmp.$$"
    cat >"$tmp" <<EOF
#!/usr/bin/env bash
# Launcher gerado por atena-mcp/install.sh — não edite, rode o install de novo.
set -euo pipefail
unset PYTHONPATH PYTHONHOME
exec "$VENV/bin/atena-mcp" "\$@"
EOF
    chmod 755 "$tmp"
    mv -f "$tmp" "$LINK"
}

do_install() {
    step "atena-mcp"
    python_ok || return 1

    mkdir -p "$APP_HOME" "$BIN_DIR"

    if [[ ! -x "$VENV/bin/python" ]]; then
        step "criando venv em $VENV"
        "$PYTHON" -m venv "$VENV"
    else
        note "venv já existe: $VENV"
    fi

    step "instalando o pacote (precisa de rede na primeira vez)"
    # `env -u`: o Jarvis exporta PYTHONPATH do app dele, e o pip enxerga o que
    # está lá como "já instalado" — instalaríamos um pacote com dependências
    # faltando. Fora do PYTHONPATH, o pip só vê o venv.
    env -u PYTHONPATH -u PYTHONHOME "$VENV/bin/python" -m pip install --quiet --upgrade pip
    env -u PYTHONPATH -u PYTHONHOME "$VENV/bin/python" -m pip install --quiet --upgrade "$ROOT"
    ok "pacote instalado em $VENV"

    write_launcher
    ok "atalho: $LINK"

    write_config_skeleton

    # Idempotente: com a chave existente ele só reimprime a pública. Rodar
    # depois de `write_launcher` para usar o mesmo wrapper do Jarvis.
    step "chave dos comandos ao PC"
    if keys_output="$("$LINK" --gen-keys 2>&1)"; then
        printf '%s\n' "$keys_output" | sed 's/^/  /'
    else
        fail "não consegui gerar a chave: $keys_output"
        return 1
    fi

    if [[ ":$PATH:" != *":$BIN_DIR:"* ]]; then
        note "$BIN_DIR não está no PATH desta sessão; o mcp.json usa o caminho absoluto, então funciona"
    fi

    print_mcp_snippet
    step "próximo passo"
    note "edite $CONFIG (url e token) e rode: $0 --check"
    note "para comandar o PC: copie $CONFIG_DIR/commands.pub para o PC e preencha [pc]"
}

do_check() {
    step "conferindo a instalação"
    local problems=0

    if [[ -x "$VENV/bin/atena-mcp" ]]; then
        ok "pacote: $VENV/bin/atena-mcp"
    else
        fail "pacote ausente — rode ./install.sh"
        problems=1
    fi

    if [[ -x "$LINK" ]]; then
        ok "atalho: $LINK"
    else
        fail "atalho ausente ou sem permissão em $LINK"
        problems=1
    fi

    if [[ "$problems" -eq 0 ]]; then
        # Exercita o wrapper inteiro: ele limpa PYTHONPATH e chama o venv.
        if version="$("$LINK" --version 2>&1)"; then
            ok "launcher: $version"
        else
            fail "o launcher falhou: $version"
            problems=1
        fi
    fi

    if [[ -f "$CONFIG" ]]; then
        ok "config: $CONFIG"
    else
        fail "config ausente em $CONFIG — rode ./install.sh"
        problems=1
    fi

    if [[ -f "$CONFIG_DIR/commands.key" ]]; then
        ok "chave dos comandos: $CONFIG_DIR/commands.key"
        note "no PC ela precisa estar como ~/.config/atena-sync/commands.pub"
    else
        note "sem chave de comandos — rode ./install.sh ou $LINK --gen-keys"
    fi

    if [[ "$problems" -ne 0 ]]; then
        return 1
    fi

    step "testando a conexão com o hub"
    local status=0
    "$LINK" --check || status=$?
    if [[ "$status" -ne 0 ]]; then
        fail "conexão falhou — ajuste $CONFIG e tente de novo"
        return "$status"
    fi

    print_mcp_snippet
}

do_uninstall() {
    local purge="$1"

    step "removendo o atalho"
    if [[ -L "$LINK" || -f "$LINK" ]]; then
        rm -f "$LINK"
        ok "removido: $LINK"
    else
        note "atalho já não existia"
    fi

    step "removendo o venv"
    if [[ -d "$APP_HOME" ]]; then
        rm -rf "$VENV"
        rmdir "$APP_HOME" 2>/dev/null || true
        ok "removido: $APP_HOME"
    else
        note "nada em $APP_HOME"
    fi

    if [[ "$purge" -eq 1 ]]; then
        step "removendo o config (o token vai junto)"
        rm -f "$CONFIG"
        # A chave privada dos comandos ao PC também é segredo: só sai no purge.
        # O `commands.pub` copiado no PC continua lá — apague-o à mão.
        rm -f "$CONFIG_DIR/commands.key" "$CONFIG_DIR/commands.pub"
        rmdir "$CONFIG_DIR" 2>/dev/null || true
        ok "removido: $CONFIG e as chaves em $CONFIG_DIR"
        note "se você copiou commands.pub para algum PC, apague-o lá também"
    else
        note "config preservado em $CONFIG (use --uninstall --purge para apagar)"
    fi
}

action="install"
purge=0

for arg in "$@"; do
    case "$arg" in
        --check)     action="check" ;;
        --uninstall) action="uninstall" ;;
        --purge)     purge=1 ;;
        -h|--help)   usage; exit 0 ;;
        *)
            fail "opção desconhecida: $arg"
            usage
            exit 2
            ;;
    esac
done

case "$action" in
    install)   do_install ;;
    check)     do_check ;;
    uninstall) do_uninstall "$purge" ;;
esac
