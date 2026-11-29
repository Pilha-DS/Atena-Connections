#!/usr/bin/env bash
#
# Instala o Atena inteiro no Linux (Arch Linux + KDE Plasma 6).
#
#   ./scripts/install-kde-arch.sh                  notas + agenda + docs + @Search + Logseq
#   ./scripts/install-kde-arch.sh --hub            inclui o Atena Hub (docker)
#   ./scripts/install-kde-arch.sh --only notes,search,logseq
#   ./scripts/install-kde-arch.sh --check          só confere, não instala nada
#   ./scripts/install-kde-arch.sh --uninstall      remove (preserva seus dados)
#
# Sequência:
#   1. confere distro, Plasma e pré-requisitos;
#   2. instala via pacman só o que falta (JDK 21, docker, toolchain do @Search…);
#   3. configura a sessão gráfica (PATH com ~/.local/bin);
#   4. aplica a guarda de CPU/memória (reserva de 10% para o sistema);
#   5. chama o install.sh de cada projeto — o build fica com quem sabe fazer;
#   6. registra os widgets do Plasma: eles aparecem em "Adicionar widgets",
#      mas nada é colocado no painel;
#   7. verifica o resultado e diz exatamente o que falhou.
#
# Este é o único script do repo que mexe em algo fora de $HOME, e só via sudo
# para o pacman. Todo o resto instala em ~/.local, ~/.config e ~/.local/share.
#
set -euo pipefail

REPO_ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
NOTES_DIR="$REPO_ROOT/jotter/linux-arch-kde"
AGENDA_DIR="$REPO_ROOT/agenda/linux-arch-kde"
DOCS_DIR="$REPO_ROOT/docs"
HUB_DIR="$REPO_ROOT/atena-hub"
SYNC_DIR="$REPO_ROOT/atena-sync"
LOGSEQ_DIR="$REPO_ROOT/logseq"
GUARD_SCRIPT="$REPO_ROOT/scripts/cpu-guard.sh"
DATA_HOME="${XDG_DATA_HOME:-$HOME/.local/share}"
CONFIG_HOME="${XDG_CONFIG_HOME:-$HOME/.config}"
STATE_DIR="${XDG_STATE_HOME:-$HOME/.local/state}/atena"
# PATH da sessão gráfica. environment.d não serve: o systemd --user ignora
# PATH vindo dali, então o PATH é fixado no drop-in do plasmashell, que é quem
# inicia os plasmoids e os apps do menu.
LEGACY_ENV_FILE="$CONFIG_HOME/environment.d/50-atena-path.conf"
PLASMASHELL_DROPIN_DIR="$CONFIG_HOME/systemd/user/plasma-plasmashell.service.d"
PLASMASHELL_DROPIN="$PLASMASHELL_DROPIN_DIR/10-atena-path.conf"
FALLBACK_PATH="/usr/local/sbin:/usr/local/bin:/usr/bin:/bin"

# Pacotes do que os apps precisam. O runtime das apps vai embutido na app image
# (createDistributable), então o JDK só é necessário para buildar.
PACMAN_PKGS=(
    jdk21-openjdk   # build dos ports Compose Desktop
    curl            # downloads do FetchContent no build do @Search
    libnotify       # notificações dos eventos do dia
    xdg-utils       # update-desktop-database
    qt6-tools       # qmllint antes de instalar o plasmoid + lupdate do @Search
    kmod            # modprobe uinput (input server do @Search)
    docker          # Atena Hub
    docker-compose  # Atena Hub
    # Toolchain e libs do @Search: o fork é compilado do código (make/ninja), não baixado.
    gcc
    cmake
    ninja
    pkgconf
    wayland-protocols   # protocolos Wayland compilados dentro do servidor
    nodejs              # roda os scripts de build do painel de extensões
    npm                 # pnpm/npm ci + npm run build do extension runtime
    pnpm                # dependências do Logseq (e do extension runtime)
    # Busca por conteúdo do @Search: essas ferramentas são chamadas em runtime
    # (arquivos -> PDFs/texto -> imagens por OCR).
    ripgrep             # nível 1: nome de arquivo e texto dentro dos arquivos
    poppler             # pdftotext: nível 2, texto de PDFs e anexos de PDF no chat
    tesseract           # nível 3, OCR das imagens
    tesseract-data-eng  # idioma do OCR
    tesseract-data-por  # idioma do OCR
    kdialog             # @Docs: seletor de arquivos nativo do "Importar…"
    qt6-base
    qt6-declarative
    layer-shell-qt
    qtkeychain-qt6
    syntax-highlighting # KF6: realce de código nos blocos de markdown
)

DO_NOTES=1
DO_AGENDA=1
DO_DOCS=1
DO_SEARCH=1
DO_HUB=0
DO_SYNC=1
DO_LOGSEQ=1
DO_WIDGETS=1
DO_GUARD=1
SKIP_DEPS=0
ASSUME_YES=0
FORCE=0
MODE="install"
SEARCH_DIR=""
PLASMA_OK=0
WIDGETS_REGISTERED=0
ERRORS=0

if [[ -t 1 ]]; then
    C_STEP=$'\033[1;36m'; C_OK=$'\033[0;32m'; C_WARN=$'\033[1;33m'
    C_ERR=$'\033[1;31m'; C_OFF=$'\033[0m'
else
    C_STEP=""; C_OK=""; C_WARN=""; C_ERR=""; C_OFF=""
fi

step() { printf '\n%s==> %s%s\n' "$C_STEP" "$*" "$C_OFF"; }
ok()   { printf '    %s✓%s %s\n' "$C_OK" "$C_OFF" "$*"; }
note() { printf '    %s\n' "$*"; }
warn() { printf '%saviso:%s %s\n' "$C_WARN" "$C_OFF" "$*" >&2; }
fail() { printf '%sfalhou:%s %s\n' "$C_ERR" "$C_OFF" "$*" >&2; ERRORS=$((ERRORS + 1)); }
die()  { printf '%serro:%s %s\n' "$C_ERR" "$C_OFF" "$*" >&2; exit 1; }

usage() {
    # Só o cabeçalho de comentário; para no primeiro comando.
    awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "${BASH_SOURCE[0]}"
    cat <<'EOF'
Opções:
  --check            confere pré-requisitos e estado; não altera nada
  --only LISTA       notes, agenda, docs, search, logseq, hub, sync, guard (separados por vírgula)
  --no-guard         não aplica a reserva de CPU/memória (scripts/cpu-guard.sh)
  --hub              instala/atualiza também o Atena Hub via docker compose
  --skip-deps        não instala pacotes (use quando já sabe que estão lá)
  --no-widgets       pula o registro dos widgets do Plasma
  --yes, -y          pacman sem confirmação
  --force            segue mesmo se a distro não for Arch
  --uninstall        remove tudo o que foi instalado (dados preservados)
  -h, --help         esta ajuda
EOF
}

# ---------------------------------------------------------------------------
# Pré-requisitos
# ---------------------------------------------------------------------------

assert_user() {
    [[ $EUID -ne 0 ]] || die "não rode como root: ele instala em \$HOME/.local.
       rode como usuário normal; o sudo é usado só no pacman."
    [[ -z "${SUDO_USER:-}" ]] || die "não rode com sudo: HOME viraria /root.
       rode: ./scripts/install-kde-arch.sh"
}

detect_distro() {
    [[ -r /etc/os-release ]] || die "não encontrei /etc/os-release"
    local id like pretty
    # shellcheck disable=SC1091
    { id="$(. /etc/os-release && printf '%s' "${ID:-}")"; } 2>/dev/null || id=""
    like="$(. /etc/os-release && printf '%s' "${ID_LIKE:-}")"
    pretty="$(. /etc/os-release && printf '%s' "${PRETTY_NAME:-}")"

    if [[ "$id" != "arch" && "$like" != *arch* ]]; then
        if [[ "$FORCE" -ne 1 ]]; then
            die "este instalador é para Arch Linux (detectei: ${pretty:-desconhecido}).
       em outra distro os pacotes e o caminho do Plasma mudam;
       use --force por sua conta e risco."
        fi
        warn "distro não é Arch (${pretty:-?}); seguindo por causa de --force"
    fi
    ok "distro: ${pretty:-Arch Linux}"
}

detect_plasma() {
    if ! command -v plasmashell >/dev/null 2>&1; then
        warn "plasmashell não encontrado: sem widgets do Plasma nesta máquina"
        return 0
    fi
    local raw version
    raw="$(plasmashell --version 2>/dev/null || true)"
    version="${raw##* }"
    if [[ "$version" == 6.* ]]; then
        PLASMA_OK=1
        ok "KDE Plasma $version"
    else
        warn "Plasma detectado em versão ${version:-desconhecida}; os widgets exigem Plasma 6"
    fi
}

# ---------------------------------------------------------------------------
# Dependências
# ---------------------------------------------------------------------------

missing_packages() {
    local pkg
    for pkg in "${PACMAN_PKGS[@]}"; do
        pacman -Q "$pkg" >/dev/null 2>&1 || printf '%s\n' "$pkg"
    done
}

install_deps() {
    step "dependências (pacman)"
    command -v pacman >/dev/null 2>&1 || { warn "pacman não encontrado; pulando"; return 0; }

    local -a missing=()
    mapfile -t missing < <(missing_packages)

    if [[ ${#missing[@]} -eq 0 ]]; then
        ok "nada faltando (${#PACMAN_PKGS[@]} pacotes conferidos)"
        return 0
    fi

    note "faltando: ${missing[*]}"
    if [[ "$SKIP_DEPS" -eq 1 ]]; then
        warn "--skip-deps: não vou instalar; o build pode falhar por isso"
        return 0
    fi
    command -v sudo >/dev/null 2>&1 || die "sudo não encontrado e faltam pacotes: ${missing[*]}"

    local -a args=(-S --needed)
    [[ "$ASSUME_YES" -eq 1 ]] && args+=(--noconfirm)
    sudo pacman "${args[@]}" "${missing[@]}" || die "pacman falhou ao instalar: ${missing[*]}"
    ok "pacotes instalados"
}

# ---------------------------------------------------------------------------
# Configuração inicial
# ---------------------------------------------------------------------------

# PATH com que o systemd --user (e portanto o plasmashell) sobe hoje. O PATH do
# shell que chama o instalador não serve de referência: ele costuma ter
# ~/.local/bin e esconde justamente o caso em que a sessão gráfica não tem.
session_path() {
    local p=""
    if command -v systemctl >/dev/null 2>&1; then
        p="$(systemctl --user show-environment 2>/dev/null \
            | sed -n 's/^PATH=//p' | head -n 1)"
    fi
    [[ -n "$p" ]] || p="$FALLBACK_PATH"
    printf '%s\n' "$p"
}

# PATH real do plasmashell em execução — é ele que os plasmoids e os apps do
# menu herdam. Cai para o do systemd --user quando ele ainda não está de pé.
plasma_path() {
    local pid=""
    pid="$(pgrep -x plasmashell 2>/dev/null | head -n 1)"
    if [[ -n "$pid" && -r "/proc/$pid/environ" ]]; then
        tr '\0' '\n' < "/proc/$pid/environ" | sed -n 's/^PATH=//p' | head -n 1
        return 0
    fi
    session_path
}

remove_session_path() {
    # Configuração antiga (PATH em environment.d): não funciona e ainda deixa
    # um `$PATH` literal no arquivo. Só removo o que é nosso.
    if [[ -f "$LEGACY_ENV_FILE" ]] \
        && grep -q "Gerado por Atena: scripts/install-kde-arch.sh" "$LEGACY_ENV_FILE" 2>/dev/null; then
        rm -f "$LEGACY_ENV_FILE"
    fi
    if [[ -f "$PLASMASHELL_DROPIN" ]] \
        && grep -q "Gerado por Atena: scripts/install-kde-arch.sh" "$PLASMASHELL_DROPIN" 2>/dev/null; then
        rm -f "$PLASMASHELL_DROPIN"
        rmdir --ignore-fail-on-non-empty "$PLASMASHELL_DROPIN_DIR" 2>/dev/null || true
    fi
    if command -v systemctl >/dev/null 2>&1; then
        systemctl --user daemon-reload >/dev/null 2>&1 || true
    fi
}

install_session_path() {
    local base=""
    base="$(session_path)"
    if [[ ":$base:" == *":$HOME/.local/bin:"* ]]; then
        ok "~/.local/bin já está no PATH da sessão gráfica"
        remove_session_path
        return 0
    fi

    # O ExecStart do plasmashell usa caminho absoluto, então trocar o PATH do
    # serviço não afeta a inicialização; só os filhos (plasmoids e apps do
    # menu) passam a achar os helpers. O valor é fixado porque Environment=
    # não expande `$PATH`; rodar o instalador de novo atualiza.
    mkdir -p "$PLASMASHELL_DROPIN_DIR" || die "não consegui criar $PLASMASHELL_DROPIN_DIR"
    cat > "$PLASMASHELL_DROPIN" <<EOF
# Gerado por Atena: scripts/install-kde-arch.sh
# O systemd --user não põe ~/.local/bin no PATH, então plasmoids e apps do
# menu não achavam os helpers (o notify-send da Agenda, o systemsettings do
# Atena…). Fixado aqui porque environment.d não aplica PATH.
[Service]
Environment=PATH=$HOME/.local/bin:$base
EOF
    ok "PATH da sessão gráfica atualizado ($PLASMASHELL_DROPIN)"
    if [[ ":$(plasma_path):" == *":$HOME/.local/bin:"* ]]; then
        ok "plasmashell já está rodando com ~/.local/bin"
    else
        warn "reinicie o plasmashell para valer agora: systemctl --user restart plasma-plasmashell"
    fi
}

configure_environment() {
    step "configuração inicial da sessão"

    mkdir -p "$STATE_DIR" || die "não consegui criar $STATE_DIR"
    ok "estado em $STATE_DIR"

    install_session_path
    export PATH="$HOME/.local/bin:$PATH"

    if command -v systemctl >/dev/null 2>&1; then
        systemctl --user daemon-reload >/dev/null 2>&1 || true
    fi

    if command -v kbuildsycoca6 >/dev/null 2>&1; then
        kbuildsycoca6 --noincremental >/dev/null 2>&1 || true
        ok "cache do KDE reconstruído (atalhos e entradas do menu)"
    fi
}

# ---------------------------------------------------------------------------
# Apps — cada projeto instala a si mesmo
# ---------------------------------------------------------------------------

required_project() {
    local dir="$1" label="$2"
    [[ -d "$dir" ]] || die "pasta do $label não encontrada: $dir"
    [[ -x "$dir/scripts/install.sh" ]] || die "instalador do $label não encontrado ou sem permissão: $dir/scripts/install.sh"
}

install_notes() {
    step "Atena Notes (desktop + widget)"
    required_project "$NOTES_DIR" "Notes"
    ( cd "$NOTES_DIR" && ./scripts/install.sh ) || die "o install.sh do Notes falhou"
    ok "app, lançador e widget instalados"
}

install_guard() {
    if [[ ! -x "$GUARD_SCRIPT" ]]; then
        fail "scripts/cpu-guard.sh não encontrado"
        return 0
    fi
    "$GUARD_SCRIPT" || fail "guarda de CPU/memória falhou (veja acima)"
}

install_sync() {
    step "Atena Sync (daemon LAN)"
    [[ -d "$SYNC_DIR" ]] || die "pasta do Atena Sync não encontrada: $SYNC_DIR"
    [[ -x "$SYNC_DIR/install.sh" ]] || die "instalador do Atena Sync não encontrado (submódulo vazio? rode 'git submodule update --init atena-sync')"
    # O pacote AUR já coloca o daemon em /usr; instalar de novo criaria dois.
    if pacman -Qq atena-sync >/dev/null 2>&1 || pacman -Qq atena-sync-bin >/dev/null 2>&1; then
        note "Atena Sync já vem do pacote AUR; pulando build local (ative com atena-sync-setup)"
        return 0
    fi
    ( cd "$SYNC_DIR" && ./install.sh ) || die "o install.sh do Atena Sync falhou"
    ok "daemon, autostart e health em 127.0.0.1:18765"
}

install_agenda() {
    step "Agenda (desktop + widget)"
    required_project "$AGENDA_DIR" "Agenda"
    ( cd "$AGENDA_DIR" && ./scripts/install.sh ) || die "o install.sh da Agenda falhou"
    ok "app, lançador, widget e autostart instalados"
}

install_docs() {
    step "Docs (desktop)"
    required_project "$DOCS_DIR" "Docs"
    ( cd "$DOCS_DIR" && ./scripts/install.sh ) || die "o install.sh do Docs falhou"
    ok "app, lançador, atalho e ícone instalados"
}

# O Logseq tem build longo (ClojureScript + Electron) e instala a própria
# toolchain em ~/.local/opt/atena-logseq-toolchain; o script dele é a fonte de
# verdade do que precisa existir.
install_logseq() {
    step "Logseq (desktop)"
    required_project "$LOGSEQ_DIR" "Logseq"
    note "build completo na primeira vez: baixa toolchain isolada e Electron"
    ( cd "$LOGSEQ_DIR" && ./scripts/install.sh ) || die "o install.sh do Logseq falhou"
    ok "app, lançador e entrada de menu instalados"
}

# O @Search é o fork do Vicinae e hoje vive no submódulo vicinae/. A busca por
# 'search*' fica como fallback para clones antigos, de antes do rename.
detect_search_dir() {
    local candidate
    for candidate in "$REPO_ROOT/vicinae" "$REPO_ROOT/search" "$REPO_ROOT"/*; do
        [[ -d "$candidate" ]] || continue
        case "${candidate##*/}" in
            vicinae|search*) ;;
            *) continue ;;
        esac
        [[ -f "$candidate/CMakeLists.txt" ]] || continue
        if [[ -x "$candidate/scripts/build-and-install.sh" ]] || [[ -x "$candidate/scripts/install.sh" ]]; then
            printf '%s\n' "$candidate"
            return 0
        fi
    done
    return 1
}

install_search() {
    step "@Search (launcher)"
    if ! SEARCH_DIR="$(detect_search_dir)"; then
        if [[ -d "$REPO_ROOT/vicinae" && ! -f "$REPO_ROOT/vicinae/CMakeLists.txt" ]]; then
            fail "o submódulo vicinae/ está vazio: rode 'git submodule update --init vicinae'"
        else
            fail "não achei a pasta do @Search (vicinae/) neste repo"
        fi
        return 0
    fi
    note "projeto: ${SEARCH_DIR#"$REPO_ROOT"/}"
    # O install.sh do upstream baixa o binário do release oficial, então ele nunca
    # carrega as nossas mudanças: o fork é compilado do código, com o script dele.
    local installer="scripts/build-and-install.sh"
    if [[ ! -x "$SEARCH_DIR/$installer" ]]; then
        installer="scripts/install.sh"
        warn "build-and-install.sh não encontrado; usando o instalador do upstream"
    fi
    # Instalação por usuário: nada de root, e o serviço systemd do vicinae cai
    # em ~/.local/share/systemd/user, que é onde o systemd --user procura.
    ( cd "$SEARCH_DIR" && "./$installer" --prefix "$HOME/.local" ) \
        || { fail "o instalador do @Search falhou"; return 0; }
    if command -v systemctl >/dev/null 2>&1; then
        systemctl --user daemon-reload >/dev/null 2>&1 || true
    fi
    ok "vicinae em ~/.local/bin/vicinae"
}

hub_port() {
    local port="8080"
    if [[ -f "$HUB_DIR/.env" ]]; then
        port="$(sed -n 's/^ATENA_HOST_PORT=\([0-9]\{1,\}\).*/\1/p' "$HUB_DIR/.env" | awk 'NR == 1')"
    fi
    printf '%s\n' "${port:-8080}"
}

port_held_by_hub() {
    docker ps --filter name=atena-hub --format '{{.Ports}}' 2>/dev/null | grep -q ":$1->"
}

install_hub() {
    step "Atena Hub (docker compose)"
    [[ -d "$HUB_DIR" ]] || { fail "pasta server/ não encontrada"; return 0; }
    [[ -f "$HUB_DIR/docker-compose.yml" ]] || { fail "o submódulo atena-hub/ está vazio: rode 'git submodule update --init atena-hub'"; return 0; }
    command -v docker >/dev/null 2>&1 || { fail "docker não instalado"; return 0; }

    if ! docker info >/dev/null 2>&1; then
        note "o daemon do docker não está acessível para este usuário."
        note "habilite e entre no grupo (depois faça logout/login):"
        note "  sudo systemctl enable --now docker"
        note "  sudo usermod -aG docker \$USER"
        fail "hub não instalado: daemon do docker inacessível"
        return 0
    fi

    # A porta 8080 é disputada (phpMyAdmin, outro dev server…). Sem esta
    # checagem o docker falha com um erro de bind que não diz o que fazer.
    local port
    port="$(hub_port)"
    if command -v ss >/dev/null 2>&1 && [[ -n "$(ss -ltnH "sport = :$port" 2>/dev/null)" ]]; then
        if ! port_held_by_hub "$port"; then
            note "a porta $port já está ocupada:"
            ss -ltnH "sport = :$port" 2>/dev/null | sed 's/^/      /'
            note "escolha outra em $HUB_DIR/.env (copie de .env.example):"
            note "  ATENA_HOST_PORT=8090"
            fail "hub não instalado: porta $port ocupada"
            return 0
        fi
        ok "porta $port já é do atena-hub; atualizando no lugar"
    fi

    ( cd "$HUB_DIR" && docker compose up -d --build ) || { fail "docker compose falhou"; return 0; }

    local i
    for i in $(seq 1 30); do
        if curl -fsS "http://127.0.0.1:$port/health" >/dev/null 2>&1; then
            ok "hub respondendo em http://127.0.0.1:$port"
            note "admin: http://127.0.0.1:$port/admin (ADMIN_USER/ADMIN_PASSWORD no .env)"
            return 0
        fi
        sleep 2
    done
    fail "o hub subiu, mas /health não respondeu em 60s (veja: docker compose logs)"
}

# ---------------------------------------------------------------------------
# Widgets do Plasma
# ---------------------------------------------------------------------------

plasmoid_id() {
    sed -n 's/.*"Id"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$1" | awk 'NR == 1'
}

register_widgets() {
    step "widgets do Plasma (registrados, sem tocar no painel)"

    if [[ "$PLASMA_OK" -ne 1 ]]; then
        warn "Plasma 6 não detectado; widgets não foram registrados"
        return 0
    fi
    if ! command -v kpackagetool6 >/dev/null 2>&1; then
        warn "kpackagetool6 ausente (pacote plasma-workspace); widgets não registrados"
        return 0
    fi

    local -a metas=()
    [[ "$DO_NOTES" -eq 1 ]] && metas+=("$NOTES_DIR"/kde/*/metadata.json)
    [[ "$DO_AGENDA" -eq 1 ]] && metas+=("$AGENDA_DIR"/kde/*/metadata.json)

    local meta pkg_dir id dest
    local found=0

    for meta in "${metas[@]}"; do
        [[ -f "$meta" ]] || continue
        # kde/ guarda mais que widget (os kwin-scripts de Notes e Agenda também
        # têm metadata.json); só Plasma/Applet vira item em "Adicionar widgets".
        grep -q '"KPackageStructure"[[:space:]]*:[[:space:]]*"Plasma/Applet"' "$meta" || continue
        pkg_dir="$(dirname "$meta")"
        id="$(plasmoid_id "$meta")"
        [[ -n "$id" ]] || { warn "metadata sem Id em $meta"; continue; }
        dest="$DATA_HOME/plasma/plasmoids/$id"
        found=1

        # kpackagetool6 é o que registra o pacote de verdade: um `cp` simples
        # deixa o widget invisível em "Adicionar widgets" até reiniciar o shell.
        if [[ -d "$dest" ]]; then
            if ! kpackagetool6 --type Plasma/Applet --upgrade "$pkg_dir" >/dev/null 2>&1; then
                # Pacote antigo instalado à mão não aceita --upgrade; troca.
                kpackagetool6 --type Plasma/Applet --remove "$id" >/dev/null 2>&1 || true
                kpackagetool6 --type Plasma/Applet --install "$pkg_dir" >/dev/null 2>&1 \
                    || { fail "não consegui registrar o widget $id"; continue; }
            fi
        else
            kpackagetool6 --type Plasma/Applet --install "$pkg_dir" >/dev/null 2>&1 \
                || { fail "não consegui registrar o widget $id"; continue; }
        fi
        ok "$id"
    done

    if [[ ${#metas[@]} -eq 0 ]]; then
        return 0
    fi

    if [[ "$found" -eq 0 ]]; then
        fail "nenhum widget válido (KPackageStructure Plasma/Applet) encontrado"
        return 0
    fi

    WIDGETS_REGISTERED=1
    kbuildsycoca6 --noincremental >/dev/null 2>&1 || true
    note "para usar: botão direito no painel -> \"Adicionar widgets…\""
    note "se não aparecerem na lista: systemctl --user restart plasma-plasmashell"
}

# ---------------------------------------------------------------------------
# Verificação
# ---------------------------------------------------------------------------

verify_file() {
    if [[ -e "$1" ]]; then
        ok "$2"
    else
        fail "$2 (esperado em $1)"
    fi
}

verify_widget() {
    if kpackagetool6 --type Plasma/Applet --list 2>/dev/null | grep -qx "$1"; then
        ok "widget $1 registrado"
    else
        fail "widget $1 não registrado"
    fi
}

verify_tool() {
    if command -v "$1" >/dev/null 2>&1; then
        ok "$2"
    else
        fail "$2 (comando '$1' não encontrado)"
    fi
}

verify() {
    step "verificação"

    if [[ "$DO_NOTES" -eq 1 ]]; then
        verify_file "$HOME/.local/opt/jotter/bin/jotter" "Notes (app)"
        verify_file "$HOME/.local/bin/jotter-toggle" "Notes (lançador)"
        verify_file "$DATA_HOME/applications/jotter.desktop" "Notes (menu + Super+N)"
    fi
    if [[ "$DO_SYNC" -eq 1 ]]; then
        verify_file "$HOME/.local/opt/atena-sync/bin/atena-sync" "Atena Sync (daemon)"
        verify_file "$HOME/.local/bin/atena-sync" "Atena Sync (lançador)"
        verify_file "$HOME/.local/opt/atena-sync-ui/bin/atena-sync-ui" "Atena Sync (GUI)"
        verify_file "$HOME/.local/bin/atena-sync-ui" "Atena Sync (GUI lançador)"
        verify_file "$CONFIG_HOME/autostart/atena-sync.desktop" "Atena Sync (autostart)"
        verify_file "$DATA_HOME/applications/atena-sync-status.desktop" "Atena Sync (console)"
        if curl -fsS "http://127.0.0.1:18765/health" >/dev/null 2>&1; then
            ok "Atena Sync (health em 127.0.0.1:18765)"
        else
            fail "Atena Sync (health em 127.0.0.1:18765)"
        fi
        if curl -fsS "http://127.0.0.1:18765/v1/sync-history" >/dev/null 2>&1; then
            ok "Atena Sync (sync-history)"
        else
            fail "Atena Sync (sync-history)"
        fi
    fi
    if [[ "$DO_AGENDA" -eq 1 ]]; then
        verify_file "$HOME/.local/opt/agenda/bin/agenda" "Agenda (app)"
        verify_file "$HOME/.local/bin/agenda-toggle" "Agenda (lançador)"
        verify_file "$DATA_HOME/applications/agenda.desktop" "Agenda (menu + Super+C)"
        verify_file "$CONFIG_HOME/autostart/agenda.desktop" "Agenda (autostart para notificações)"
        # Optional: a machine without python-dbus keeps the Plasma server, so
        # only check these when the project installed them.
        if [[ -x "$HOME/.local/bin/atena-notifyd" ]]; then
            verify_file "$HOME/.local/bin/atena-notifyd" "Agenda (servidor de notificações)"
            verify_file "$HOME/.local/bin/atena-notify" "Agenda (dnd/histórico)"
            verify_file "$CONFIG_HOME/systemd/user/atena-notify.service" "Agenda (serviço do servidor)"
        fi
    fi
    if [[ "$DO_DOCS" -eq 1 ]]; then
        verify_file "$HOME/.local/opt/docs/bin/docs" "Docs (app)"
        verify_file "$HOME/.local/bin/docs-toggle" "Docs (lançador)"
        verify_file "$DATA_HOME/applications/docs.desktop" "Docs (menu + Super+Shift+D)"
    fi
    if [[ "$DO_LOGSEQ" -eq 1 ]]; then
        verify_file "$HOME/.local/opt/atena-logseq" "Logseq (app)"
        verify_file "$HOME/.local/bin/atena-logseq" "Logseq (lançador)"
        verify_file "$DATA_HOME/applications/atena-logseq.desktop" "Logseq (menu)"
    fi
    if [[ "$DO_SEARCH" -eq 1 && -n "$SEARCH_DIR" ]]; then
        verify_file "$HOME/.local/bin/vicinae" "@Search (binário)"
        verify_file "$HOME/.local/libexec/vicinae/vicinae-server" "@Search (servidor)"
        verify_file "$DATA_HOME/systemd/user/vicinae.service" "@Search (serviço systemd)"
        verify_tool rg "@Search (busca por arquivos e texto)"
        verify_tool pdftotext "@Search (PDFs na busca e nos anexos)"
        verify_tool tesseract "@Search (OCR de imagens)"
    fi
    if [[ "$DO_WIDGETS" -eq 1 && "$PLASMA_OK" -eq 1 ]]; then
        [[ "$DO_NOTES" -eq 1 ]] && verify_widget "org.jotter.widget"
        [[ "$DO_AGENDA" -eq 1 ]] && verify_widget "org.agenda.widget"
    fi
    # KWin scripts: they are what keep the windows out of Ctrl+Tab and the
    # taskbar. Installed by each project's own install.sh.
    if [[ "$PLASMA_OK" -eq 1 ]]; then
        [[ "$DO_NOTES" -eq 1 ]] && verify_file "$DATA_HOME/kwin/scripts/jotter-widget/contents/code/main.js" "Notes (script do KWin)"
        [[ "$DO_AGENDA" -eq 1 ]] && verify_file "$DATA_HOME/kwin/scripts/agenda-widget/contents/code/main.js" "Agenda (script do KWin)"
    fi
    if [[ "$DO_GUARD" -eq 1 ]]; then
        if "$GUARD_SCRIPT" --check >/dev/null 2>&1; then
            ok "guarda de CPU e memória (reserva de 10%)"
        else
            fail "guarda de CPU e memória divergente (rode scripts/cpu-guard.sh --check)"
        fi
    fi
    if [[ "$DO_HUB" -eq 1 ]]; then
        if docker ps --filter name=atena-hub --format '{{.Names}}' 2>/dev/null | grep -qx "atena-hub"; then
            ok "container atena-hub em execução"
        else
            fail "container atena-hub não está rodando"
        fi
    fi
}

# ---------------------------------------------------------------------------
# Desinstalação
# ---------------------------------------------------------------------------

uninstall() {
    step "removendo o que foi instalado (seus dados ficam)"

    if [[ -x "$NOTES_DIR/scripts/install.sh" ]]; then
        ( cd "$NOTES_DIR" && ./scripts/install.sh uninstall ) || warn "uninstall do Notes falhou"
    fi
    if [[ -x "$SYNC_DIR/install.sh" ]]; then
        ( cd "$SYNC_DIR" && ./install.sh uninstall ) || warn "uninstall do Atena Sync falhou"
    fi
    if [[ -x "$AGENDA_DIR/scripts/install.sh" ]]; then
        ( cd "$AGENDA_DIR" && ./scripts/install.sh uninstall ) || warn "uninstall da Agenda falhou"
    fi
    if [[ -x "$DOCS_DIR/scripts/install.sh" ]]; then
        ( cd "$DOCS_DIR" && ./scripts/install.sh uninstall ) || warn "uninstall do Docs falhou"
    fi
    if [[ -x "$LOGSEQ_DIR/scripts/install.sh" ]]; then
        ( cd "$LOGSEQ_DIR" && ./scripts/install.sh uninstall ) || warn "uninstall do Logseq falhou"
    fi
    if SEARCH_DIR="$(detect_search_dir)"; then
        local uninstaller="scripts/install.sh"
        [[ -x "$SEARCH_DIR/scripts/build-and-install.sh" ]] && uninstaller="scripts/build-and-install.sh"
        ( cd "$SEARCH_DIR" && "./$uninstaller" --uninstall --prefix "$HOME/.local" ) \
            || warn "uninstall do @Search falhou"
    fi
    if [[ "$DO_GUARD" -eq 1 && -x "$GUARD_SCRIPT" ]]; then
        "$GUARD_SCRIPT" --uninstall || warn "uninstall da guarda de CPU/memória falhou"
    fi
    remove_session_path
    if command -v kbuildsycoca6 >/dev/null 2>&1; then
        kbuildsycoca6 --noincremental >/dev/null 2>&1 || true
    fi

    ok "apps, lançadores e widgets removidos"
    note "preservados: ~/.config/{jotter,agenda,docs,atena-sync,Logseq}, ~/.logseq, ~/.local/share/atena-sync, bancos locais, pasta do Docs e volumes do docker"
}

# ---------------------------------------------------------------------------
# --check
# ---------------------------------------------------------------------------

check() {
    step "pré-requisitos"
    local -a missing=()
    mapfile -t missing < <(missing_packages)

    if [[ ${#missing[@]} -eq 0 ]]; then
        ok "pacotes: nada faltando"
    else
        warn "pacotes faltando: ${missing[*]}"
        note "serão instalados com: sudo pacman -S --needed ${missing[*]}"
    fi

    if SEARCH_DIR="$(detect_search_dir)"; then
        ok "@Search: ${SEARCH_DIR#"$REPO_ROOT"/}"
    elif [[ -d "$REPO_ROOT/vicinae" ]]; then
        warn "@Search: submódulo vicinae/ vazio (rode 'git submodule update --init vicinae')"
    else
        warn "@Search: pasta não encontrada (será pulado)"
    fi

    if [[ "$DO_HUB" -eq 1 ]]; then
        local port
        port="$(hub_port)"
        if command -v ss >/dev/null 2>&1 && [[ -n "$(ss -ltnH "sport = :$port" 2>/dev/null)" ]]; then
            if port_held_by_hub "$port"; then
                ok "hub: porta $port já publicada pelo atena-hub"
            else
                warn "hub: porta $port ocupada por outro serviço (use ATENA_HOST_PORT no server/.env)"
            fi
        else
            ok "hub: porta $port livre"
        fi
    fi

    local sess_path
    sess_path="$(plasma_path)"
    if [[ ":$sess_path:" == *":$HOME/.local/bin:"* ]]; then
        ok "PATH da sessão gráfica: ~/.local/bin presente"
    elif [[ -f "$PLASMASHELL_DROPIN" ]]; then
        note "PATH da sessão gráfica: drop-in pronto; reinicie o plasmashell para aplicar"
    else
        note "PATH da sessão gráfica: ~/.local/bin ausente (rode ./scripts/install-kde-arch.sh)"
    fi

    step "o que já está instalado"
    local entry
    for entry in \
        "$HOME/.local/opt/jotter/bin/jotter:Notes" \
        "$HOME/.local/opt/agenda/bin/agenda:Agenda" \
        "$HOME/.local/opt/docs/bin/docs:Docs" \
        "$HOME/.local/opt/atena-logseq:Logseq" \
        "$HOME/.local/bin/vicinae:@Search"; do
        if [[ -e "${entry%%:*}" ]]; then
            ok "${entry##*:}: instalado"
        else
            note "${entry##*:}: ainda não instalado"
        fi
    done
    if [[ "$PLASMA_OK" -eq 1 ]]; then
        local id
        for id in org.jotter.widget org.agenda.widget; do
            if kpackagetool6 --type Plasma/Applet --list 2>/dev/null | grep -qx "$id"; then
                ok "widget $id registrado"
            else
                note "widget $id não registrado"
            fi
        done
    fi

    if [[ -x "$GUARD_SCRIPT" ]]; then
        if "$GUARD_SCRIPT" --check >/dev/null 2>&1; then
            ok "guarda de CPU e memória: ativa"
        else
            note "guarda de CPU e memória: ausente ou divergente"
        fi
    fi

    step "resumo"
    note "este comando não alterou nada."
    note "para instalar: ./scripts/install-kde-arch.sh"
}

# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------

parse_args() {
    while [[ $# -gt 0 ]]; do
        case "$1" in
            -h|--help)   usage; exit 0 ;;
            --check)     MODE="check" ;;
            --uninstall) MODE="uninstall" ;;
            --hub)       DO_HUB=1 ;;
            --no-widgets) DO_WIDGETS=0 ;;
            --no-guard)  DO_GUARD=0 ;;
            --skip-deps) SKIP_DEPS=1 ;;
            --force)     FORCE=1 ;;
            --yes|-y)    ASSUME_YES=1 ;;
            --only)
                shift
                [[ -n "${1:-}" ]] || die "--only precisa de uma lista: notes,agenda,docs,search,logseq,hub,sync,guard"
                DO_NOTES=0; DO_AGENDA=0; DO_DOCS=0; DO_SEARCH=0; DO_HUB=0; DO_SYNC=0; DO_LOGSEQ=0; DO_GUARD=0
                local item
                local IFS=,
                for item in $1; do
                    case "$item" in
                        notes)   DO_NOTES=1 ;;
                        agenda)  DO_AGENDA=1 ;;
                        docs)    DO_DOCS=1 ;;
                        search)  DO_SEARCH=1 ;;
                        logseq)  DO_LOGSEQ=1 ;;
                        hub)     DO_HUB=1 ;;
                        sync)    DO_SYNC=1 ;;
                        guard)   DO_GUARD=1 ;;
                        *) die "--only não conhece '$item' (use notes, agenda, docs, search, logseq, hub, sync, guard)" ;;
                    esac
                done
                unset IFS
                ;;
            *) die "opção desconhecida: $1 (use --help)" ;;
        esac
        shift
    done
}

root_followups() {
    local pending=()

    if [[ "$DO_SEARCH" -eq 1 ]]; then
        local input_bin=""
        local candidate
        for candidate in \
            "$HOME/.local/libexec/vicinae/vicinae-input-server" \
            "$HOME/.local/lib/vicinae/usr/libexec/vicinae/vicinae-input-server"; do
            if [[ -x "$candidate" ]]; then
                input_bin="$candidate"
                break
            fi
        done
        if ! lsmod 2>/dev/null | grep -q '^uinput'; then
            pending+=("sudo modprobe uinput")
        fi
        if [[ -n "$input_bin" ]]; then
            if ! command -v getcap >/dev/null 2>&1 || [[ -z "$(getcap "$input_bin" 2>/dev/null)" ]]; then
                pending+=("sudo setcap cap_dac_override=ep $input_bin")
            fi
        fi
    fi

    if [[ "$DO_HUB" -eq 1 ]] && ! id -nG 2>/dev/null | tr ' ' '\n' | grep -qx docker; then
        pending+=("sudo usermod -aG docker \$USER   # e faça logout/login")
    fi

    if [[ "$DO_GUARD" -eq 1 ]] && ! systemctl is-active --quiet systemd-oomd 2>/dev/null; then
        pending+=("sudo systemctl enable --now systemd-oomd.service systemd-oomd.socket   # mata um app em vez de travar")
    fi

    if [[ ${#pending[@]} -eq 0 ]]; then
        return 0
    fi

    printf '\n%sPendências que precisam de root:%s\n' "$C_WARN" "$C_OFF"
    printf '  %s\n' "${pending[@]}"
    note "são opcionais; sem elas os apps funcionam, mas perdem o recurso indicado."
}

summary() {
    step "pronto"
    if [[ "$ERRORS" -gt 0 ]]; then
        printf '%s%d problema(s) na verificação — veja os "falhou" acima.%s\n' \
            "$C_ERR" "$ERRORS" "$C_OFF"
    else
        ok "tudo instalado e verificado"
    fi

    local -a lines=()
    if [[ "$DO_NOTES" -eq 1 ]]; then
        lines+=("Super+N        abre/fecha o Notes")
    fi
    if [[ "$DO_AGENDA" -eq 1 ]]; then
        lines+=("Super+C        abre/fecha a Agenda")
    fi
    if [[ "$DO_DOCS" -eq 1 ]]; then
        lines+=("Super+Shift+D  abre/fecha o Docs")
    fi
    if [[ "$DO_WIDGETS" -eq 1 && "$WIDGETS_REGISTERED" -eq 1 ]]; then
        lines+=("widgets        botão direito no painel -> \"Adicionar widgets…\"")
    fi
    if [[ ${#lines[@]} -gt 0 ]]; then
        printf '\nAtalhos e widgets:\n'
        printf '    %s\n' "${lines[@]}"
    fi

    cat <<EOF

Mudou código de algum projeto? Rode de novo:
  ./scripts/install-kde-arch.sh --only notes
  ./scripts/install-kde-arch.sh --only sync
  ./scripts/install-kde-arch.sh --only agenda
  ./scripts/install-kde-arch.sh --only docs
  ./scripts/install-kde-arch.sh --only search
  ./scripts/install-kde-arch.sh --only logseq

A regra .cursor/rules/bash-installer.mdc existe para lembrar de atualizar este
script sempre que um projeto passar a instalar algo novo.

EOF

    root_followups
}

main() {
    parse_args "$@"

    step "ambiente"
    assert_user
    detect_distro
    detect_plasma

    if [[ "$MODE" = "check" ]]; then
        check
        return 0
    fi

    if [[ "$MODE" = "uninstall" ]]; then
        uninstall
        return 0
    fi

    install_deps
    configure_environment

    if [[ "$DO_GUARD" -eq 1 ]]; then
        install_guard
    fi
    if [[ "$DO_SYNC" -eq 1 ]]; then
        install_sync
    fi
    [[ "$DO_NOTES" -eq 1 ]]  && install_notes
    [[ "$DO_AGENDA" -eq 1 ]] && install_agenda
    # `if` and not `cond && comando`: with `set -e`, a false condition in a
    # standalone list is a trap waiting for the next edit.
    if [[ "$DO_DOCS" -eq 1 ]]; then
        install_docs
    fi
    [[ "$DO_SEARCH" -eq 1 ]] && install_search
    [[ "$DO_LOGSEQ" -eq 1 ]] && install_logseq
    [[ "$DO_HUB" -eq 1 ]]    && install_hub

    if [[ "$DO_WIDGETS" -eq 1 ]]; then
        register_widgets
    fi

    verify
    summary

    if [[ "$ERRORS" -gt 0 ]]; then
        exit 1
    fi
}

main "$@"
