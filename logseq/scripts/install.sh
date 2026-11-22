#!/usr/bin/env bash
#
# Instala o Logseq (fork Atena) para o usuário atual, sem root.
#
#   ./scripts/install.sh              builda o release e instala
#   ./scripts/install.sh --skip-build usa o zip já gerado em static/dist
#   ./scripts/install.sh --check      só confere, não altera nada
#   ./scripts/install.sh uninstall    remove (mantém ~/.logseq e ~/.config/Logseq)
#
# O app vai para ~/.local/opt/atena-logseq; o lançador fica em ~/.local/bin e a
# entrada de menu em ~/.local/share/applications.
#
set -euo pipefail

PROJECT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
OPT_DIR="$HOME/.local/opt/atena-logseq"
BIN_DIR="$HOME/.local/bin"
LAUNCHER="$BIN_DIR/atena-logseq"
DATA_HOME="${XDG_DATA_HOME:-$HOME/.local/share}"
DESKTOP="$DATA_HOME/applications/atena-logseq.desktop"
ICON="$DATA_HOME/icons/hicolor/512x512/apps/atena-logseq.png"
TOOLCHAIN="$PROJECT_DIR/scripts/toolchain.sh"
DIST_DIR="$PROJECT_DIR/static/dist"

MODE="install"
DO_BUILD=1

usage() { sed -n '2,12p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; }

for arg in "$@"; do
    case "$arg" in
        uninstall) MODE="uninstall" ;;
        --check) MODE="check" ;;
        --skip-build) DO_BUILD=0 ;;
        -h|--help) usage; exit 0 ;;
        *) printf 'erro: opção desconhecida: %s (use --help)\n' "$arg" >&2; exit 1 ;;
    esac
done

step() { printf '\n==> %s\n' "$*"; }
ok()   { printf '    ✓ %s\n' "$*"; }
note() { printf '    %s\n' "$*"; }
warn() { printf 'aviso: %s\n' "$*" >&2; }
die()  { printf 'erro: %s\n' "$*" >&2; exit 1; }

project_version() {
    sed -n 's/.*"version"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' \
        "$PROJECT_DIR/resources/package.json" | awk 'NR == 1'
}

find_artifact() {
    # O electron-builder gera Logseq-linux-x64-<versão>.zip em static/dist.
    local newest
    newest="$(find "$DIST_DIR" -maxdepth 1 -name '*linux*x64*.zip' -printf '%T@ %p\n' 2>/dev/null \
        | sort -n | tail -1 | cut -d' ' -f2-)"
    [[ -n "$newest" ]] || return 1
    printf '%s\n' "$newest"
}

use_toolchain() {
    [[ -x "$TOOLCHAIN" ]] || die "toolchain não encontrada: $TOOLCHAIN"
    ATENA_LOGSEQ_TOOLCHAIN="${ATENA_LOGSEQ_TOOLCHAIN:-$HOME/.local/opt/atena-logseq-toolchain}"
    export PATH="$ATENA_LOGSEQ_TOOLCHAIN/node/bin:$ATENA_LOGSEQ_TOOLCHAIN/pnpm/node_modules/.bin:$ATENA_LOGSEQ_TOOLCHAIN/clojure/bin:$ATENA_LOGSEQ_TOOLCHAIN:$PATH"
}

do_build() {
    step "toolchain (node 24, clojure, babashka)"
    "$TOOLCHAIN"
    use_toolchain

    command -v pnpm >/dev/null 2>&1 || die "pnpm não encontrado (npm i -g pnpm)"
    command -v java >/dev/null 2>&1 || die "java não encontrado (JDK 21)"

    step "dependências do app (pnpm)"
    if [[ ! -d "$PROJECT_DIR/node_modules" ]]; then
        ( cd "$PROJECT_DIR" && pnpm install --frozen-lockfile )
    fi
    ok "node_modules presente"

    step "release desktop (cljs + webpack + electron-builder)"
    note "primeira vez baixa o Electron e leva vários minutos; o log é longo."
    ( cd "$PROJECT_DIR" && pnpm release-electron ) \
        || die "o build de release falhou (veja a saída acima)"
    ok "artefatos em static/dist"
}

installed_bin() {
    # O nome do executável muda com o productName do electron-builder.
    find "$OPT_DIR" -maxdepth 2 -type f \( -name 'Logseq' -o -name 'logseq' \) \
        -perm -u+x 2>/dev/null | head -1
}

install_app() {
    local zip tmp bin_rel bin_abs
    zip="$(find_artifact)" || die "não achei o zip do release; rode sem --skip-build"

    step "instalando $(basename "$zip")"
    tmp="$(mktemp -d)"
    # shellcheck disable=SC2064
    trap "rm -rf '$tmp'" EXIT

    unzip -q "$zip" -d "$tmp" || die "não consegui descompactar $zip"

    # O zip pode vir com uma pasta na raiz ou com os arquivos soltos.
    bin_rel="$(cd "$tmp" && find . -maxdepth 2 -type f \( -name 'Logseq' -o -name 'logseq' \) -perm -u+x | head -1)"
    [[ -n "$bin_rel" ]] || die "o zip não tem o executável (Logseq/logseq)"
    bin_rel="${bin_rel#./}"

    rm -rf "$OPT_DIR"
    mkdir -p "$OPT_DIR"
    if [[ "$bin_rel" == */* ]]; then
        cp -a "$tmp/${bin_rel%%/*}/." "$OPT_DIR/"
    else
        cp -a "$tmp/." "$OPT_DIR/"
    fi
    bin_abs="$(installed_bin)"
    [[ -n "$bin_abs" ]] || die "não achei o executável depois de descompactar"
    chmod +x "$bin_abs"
    ok "app em $OPT_DIR"

    mkdir -p "$BIN_DIR" "$(dirname "$DESKTOP")" "$(dirname "$ICON")"
    cat > "$LAUNCHER" <<EOF
#!/usr/bin/env bash
# Gerado por logseq/scripts/install.sh
exec "$bin_abs" --no-sandbox "\$@"
EOF
    chmod +x "$LAUNCHER"
    ok "lançador em $LAUNCHER"

    cp "$PROJECT_DIR/resources/icons/logseq.png" "$ICON"
    ok "ícone em $ICON"

    cat > "$DESKTOP" <<EOF
[Desktop Entry]
Version=1.0
Name=Logseq (Atena)
GenericName=Notes
Comment=Logseq do monorepo Atena — notas e gerenciamento de projetos
Exec=$bin_abs --no-sandbox %U
Icon=$ICON
Terminal=false
Type=Application
Categories=Office;Productivity;Utility;TextEditor;
MimeType=x-scheme-handler/logseq;
StartupWMClass=Logseq
EOF
    chmod +x "$DESKTOP"
    if command -v update-desktop-database >/dev/null 2>&1; then
        update-desktop-database "$(dirname "$DESKTOP")" >/dev/null 2>&1 || true
    fi
    ok "entrada de menu em $DESKTOP"

    verify
}

verify() {
    step "verificação"
    local entry rc=0
    if [[ -n "$(installed_bin)" ]]; then
        ok "executável do app"
    else
        printf 'falhou: executável do app (nenhum Logseq/logseq em %s)\n' "$OPT_DIR" >&2
        rc=1
    fi
    for entry in \
        "$LAUNCHER:lançador" \
        "$DESKTOP:entrada de menu" \
        "$ICON:ícone"; do
        if [[ -e "${entry%%:*}" ]]; then
            ok "${entry##*:}"
        else
            printf 'falhou: %s (esperado em %s)\n' "${entry##*:}" "${entry%%:*}" >&2
            rc=1
        fi
    done
    return "$rc"
}

check() {
    step "toolchain"
    "$TOOLCHAIN" --check || warn "toolchain incompleta (run ./scripts/toolchain.sh)"

    step "release"
    local zip
    if zip="$(find_artifact)"; then
        ok "artefato: $(basename "$zip")"
    else
        note "nenhum zip em static/dist (o build ainda não rodou)"
    fi

    step "instalação"
    local entry
    if [[ -n "$(installed_bin)" ]]; then ok "app"; else note "app ainda não instalado"; fi
    for entry in "$LAUNCHER:lançador" "$DESKTOP:menu" "$ICON:ícone"; do
        if [[ -e "${entry%%:*}" ]]; then
            ok "${entry##*:}"
        else
            note "${entry##*:} ainda não instalado"
        fi
    done
    note "versão do projeto: $(project_version)"
}

uninstall() {
    step "removendo Logseq (Atena)"
    rm -rf "$OPT_DIR"
    rm -f "$LAUNCHER" "$DESKTOP" "$ICON"
    # O app cria ~/.local/bin/logseq na primeira abertura (lançador do CLI).
    # Só removemos se for esse lançador gerenciado, nunca um logseq do usuário.
    if [[ -f "$BIN_DIR/logseq" ]] && grep -q 'logseq-cli-managed' "$BIN_DIR/logseq" 2>/dev/null; then
        rm -f "$BIN_DIR/logseq"
        ok "lançador do CLI removido ($BIN_DIR/logseq)"
    fi
    if command -v update-desktop-database >/dev/null 2>&1; then
        update-desktop-database "$(dirname "$DESKTOP")" >/dev/null 2>&1 || true
    fi
    ok "app, lançador e entrada de menu removidos"
    note "preservados: ~/.logseq (grafos), ~/.config/Logseq e este repositório"
}

main() {
    case "$MODE" in
        check) check ;;
        uninstall) uninstall ;;
        install)
            if [[ "$DO_BUILD" -eq 1 ]]; then
                do_build
            fi
            install_app
            ;;
    esac
}

main
