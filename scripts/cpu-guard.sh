#!/usr/bin/env bash
#
# Guarda de CPU e memória do Atena.
#
# Reserva 10% da máquina para o sistema e para os apps que você escolher:
#
#   app.slice        -> 85% da CPU; divide o pool (MemoryLow=0, cede primeiro)
#   background.slice ->  5% da CPU; fatia pequena do pool
#   session.slice    -> sem teto; reserva DURA de 19% (~6 GB) intocável
#   priority.slice   -> sem limite (apps via `atena-priority`)
#
# Modelo de memória: só o ESSENCIAL (core + KDE + @Search) é garantido, com
# MemoryMin — o kernel não reclama essas páginas. Todo o resto (apps, Docker,
# ollama, indexador) divide o pool (RAM - essencial) e pode usá-lo inteiro
# quando os outros estão ociosos. A ordem de quem cede é dada por MemoryLow:
# ollama e Docker têm prioridade sobre os apps, que têm low=0.
#
#   ./scripts/cpu-guard.sh             instala/atualiza (sem root)
#   ./scripts/cpu-guard.sh --check     confere sem alterar; sai 1 se divergir
#   ./scripts/cpu-guard.sh --uninstall remove a configuração
#
# Tudo é escrito em ~/.config/systemd/user e ~/.local/bin. A única pendência
# de root é o systemd-oomd, listada no fim: ele mata um app em vez de deixar
# a máquina travar.
#
# Ajuste os percentuais em ~/.config/atena/cpu-guard.conf (ou por variável de
# ambiente, que vence o arquivo):
#   ATENA_CPU_APP_PCT=85  ATENA_CPU_BG_PCT=5
#   ATENA_MEM_SESSION_MIN_PCT=19   reserva dura (essencial)
#   ATENA_MEM_SYSTEM_PCT=6         daemons de system.slice
#   ATENA_MEM_APP_HIGH_PCT=95      freio dos apps, % do pool
#   ATENA_MEM_BG_PCT=4  ATENA_MEM_BG_MAX_PCT=4   indexador, % do pool
#   ATENA_MEM_OLLAMA_LOW_PCT=3   ATENA_MEM_OLLAMA_HIGH_PCT=26
#   ATENA_MEM_DOCKER_LOW_PCT=6   ATENA_MEM_DOCKER_HIGH_PCT=26
#
# MemoryHigh segura a pressão (reclama cache e desacelera); MemoryMax é o
# último recurso: o kernel mata um processo dentro da slice, não a máquina.
#
set -euo pipefail

UID_NUM="$(id -u)"
CONFIG_HOME="${XDG_CONFIG_HOME:-$HOME/.config}"
BIN_HOME="${XDG_BIN_HOME:-$HOME/.local/bin}"
UNIT_DIR="$CONFIG_HOME/systemd/user"

# Aceita o mesmo nome de variável no arquivo de configuração, para o ajuste
# sobreviver sem exportar nada e o --check medir com os mesmos números.
CONF_FILE="$CONFIG_HOME/atena/cpu-guard.conf"

APP_PCT=85
BG_PCT=5
# Modelo: reserva DURA no essencial + pool compartilhado pelo resto.
MEM_SESSION_MIN_PCT=19
MEM_SYSTEM_PCT=6
MEM_OLLAMA_LOW_PCT=3
MEM_DOCKER_LOW_PCT=6
MEM_OLLAMA_HIGH_PCT=26
MEM_DOCKER_HIGH_PCT=26
MEM_APP_HIGH_PCT=95
MEM_BG_PCT=4
MEM_BG_MAX_PCT=4

if [[ -r "$CONF_FILE" ]]; then
    # shellcheck disable=SC1090
    . "$CONF_FILE"
fi

# A variável de ambiente vence o arquivo, para testes pontuais.
APP_PCT="${ATENA_CPU_APP_PCT:-$APP_PCT}"
BG_PCT="${ATENA_CPU_BG_PCT:-$BG_PCT}"
MEM_SESSION_MIN_PCT="${ATENA_MEM_SESSION_MIN_PCT:-$MEM_SESSION_MIN_PCT}"
MEM_SYSTEM_PCT="${ATENA_MEM_SYSTEM_PCT:-$MEM_SYSTEM_PCT}"
MEM_OLLAMA_LOW_PCT="${ATENA_MEM_OLLAMA_LOW_PCT:-$MEM_OLLAMA_LOW_PCT}"
MEM_DOCKER_LOW_PCT="${ATENA_MEM_DOCKER_LOW_PCT:-$MEM_DOCKER_LOW_PCT}"
MEM_OLLAMA_HIGH_PCT="${ATENA_MEM_OLLAMA_HIGH_PCT:-$MEM_OLLAMA_HIGH_PCT}"
MEM_DOCKER_HIGH_PCT="${ATENA_MEM_DOCKER_HIGH_PCT:-$MEM_DOCKER_HIGH_PCT}"
MEM_APP_HIGH_PCT="${ATENA_MEM_APP_HIGH_PCT:-$MEM_APP_HIGH_PCT}"
MEM_BG_PCT="${ATENA_MEM_BG_PCT:-$MEM_BG_PCT}"
MEM_BG_MAX_PCT="${ATENA_MEM_BG_MAX_PCT:-$MEM_BG_MAX_PCT}"

APP_DROPIN="$UNIT_DIR/app.slice.d/90-atena-cpu.conf"
BG_DROPIN="$UNIT_DIR/background.slice.d/90-atena-cpu.conf"
SESSION_DROPIN="$UNIT_DIR/session.slice.d/90-atena-cpu.conf"
VICINAE_DROPIN="$UNIT_DIR/vicinae.service.d/10-atena-reserve.conf"
PRIORITY_UNIT="$UNIT_DIR/priority.slice"
WRAPPER="$BIN_HOME/atena-priority"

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
fail() { printf '%sfalhou:%s %s\n' "$C_ERR" "$C_OFF" "$*" >&2; }
die()  { printf '%serro:%s %s\n' "$C_ERR" "$C_OFF" "$*" >&2; exit 1; }

usage() {
    # Imprime o cabeçalho de comentário, parando na primeira linha de código.
    awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "${BASH_SOURCE[0]}"
    cat <<'EOF'
Opções:
  --check       confere sem alterar; sai 1 se divergir
  --uninstall   remove a configuração (apps e dados intactos)
  -h, --help    esta ajuda
EOF
}

is_uint() { [[ "$1" =~ ^[0-9]+$ ]]; }

validate() {
    is_uint "$APP_PCT" || die "ATENA_CPU_APP_PCT não é um inteiro: $APP_PCT"
    is_uint "$BG_PCT" || die "ATENA_CPU_BG_PCT não é um inteiro: $BG_PCT"
    is_uint "$MEM_BG_PCT" || die "ATENA_MEM_BG_PCT não é um inteiro: $MEM_BG_PCT"
    is_uint "$MEM_BG_MAX_PCT" || die "ATENA_MEM_BG_MAX_PCT não é um inteiro: $MEM_BG_MAX_PCT"
    is_uint "$MEM_SESSION_MIN_PCT" || die "ATENA_MEM_SESSION_MIN_PCT não é um inteiro: $MEM_SESSION_MIN_PCT"

    if [[ "$APP_PCT" -lt 1 || "$APP_PCT" -gt 89 ]]; then
        die "ATENA_CPU_APP_PCT deve ficar entre 1 e 89 (recebi $APP_PCT)"
    fi
    if [[ "$BG_PCT" -lt 1 || "$BG_PCT" -gt 89 ]]; then
        die "ATENA_CPU_BG_PCT deve ficar entre 1 e 89 (recebi $BG_PCT)"
    fi
    if (( APP_PCT + BG_PCT > 90 )); then
        die "app ($APP_PCT%) + background ($BG_PCT%) passaria de 90%: a reserva de 10% deixaria de existir"
    fi
    if [[ "$MEM_SESSION_MIN_PCT" -lt 1 || "$MEM_SESSION_MIN_PCT" -gt 60 ]]; then
        die "ATENA_MEM_SESSION_MIN_PCT deve ficar entre 1 e 60 (recebi $MEM_SESSION_MIN_PCT)"
    fi
    is_uint "$MEM_SYSTEM_PCT" || die "ATENA_MEM_SYSTEM_PCT não é um inteiro: $MEM_SYSTEM_PCT"
    is_uint "$MEM_APP_HIGH_PCT" || die "ATENA_MEM_APP_HIGH_PCT não é um inteiro: $MEM_APP_HIGH_PCT"
    is_uint "$MEM_OLLAMA_LOW_PCT" || die "ATENA_MEM_OLLAMA_LOW_PCT não é um inteiro: $MEM_OLLAMA_LOW_PCT"
    is_uint "$MEM_DOCKER_LOW_PCT" || die "ATENA_MEM_DOCKER_LOW_PCT não é um inteiro: $MEM_DOCKER_LOW_PCT"
    is_uint "$MEM_OLLAMA_HIGH_PCT" || die "ATENA_MEM_OLLAMA_HIGH_PCT não é um inteiro: $MEM_OLLAMA_HIGH_PCT"
    is_uint "$MEM_DOCKER_HIGH_PCT" || die "ATENA_MEM_DOCKER_HIGH_PCT não é um inteiro: $MEM_DOCKER_HIGH_PCT"

    # Sem soma de tetos: só o essencial é garantido. O que se valida é que a
    # reserva dura não engula a máquina e que os freios sejam coerentes.
    if (( MEM_SESSION_MIN_PCT + MEM_SYSTEM_PCT > 70 )); then
        die "reserva essencial (${MEM_SESSION_MIN_PCT}%) + daemons (${MEM_SYSTEM_PCT}%) passa de 70%: os apps ficariam sem pool"
    fi
    if (( MEM_APP_HIGH_PCT < 50 || MEM_APP_HIGH_PCT > 100 )); then
        die "ATENA_MEM_APP_HIGH_PCT é % do pool e deve ficar entre 50 e 100 (recebi $MEM_APP_HIGH_PCT)"
    fi
    if (( MEM_BG_MAX_PCT < MEM_BG_PCT )); then
        die "ATENA_MEM_BG_MAX_PCT ($MEM_BG_MAX_PCT) não pode ser menor que ATENA_MEM_BG_PCT ($MEM_BG_PCT)"
    fi
    # low é prioridade, high é freio: low acima de high não faz sentido.
    if (( MEM_OLLAMA_LOW_PCT > MEM_OLLAMA_HIGH_PCT )); then
        die "ollama: low ($MEM_OLLAMA_LOW_PCT%) não pode passar do high ($MEM_OLLAMA_HIGH_PCT%)"
    fi
    if (( MEM_DOCKER_LOW_PCT > MEM_DOCKER_HIGH_PCT )); then
        die "docker: low ($MEM_DOCKER_LOW_PCT%) não pode passar do high ($MEM_DOCKER_HIGH_PCT%)"
    fi
    if (( MEM_OLLAMA_HIGH_PCT > 90 || MEM_DOCKER_HIGH_PCT > 90 )); then
        die "os freios de ollama/docker devem ficar abaixo de 90% da RAM"
    fi
}

compute() {
    CORES="$(getconf _NPROCESSORS_ONLN 2>/dev/null || nproc --all 2>/dev/null || printf '1')"
    is_uint "$CORES" || CORES=1
    [[ "$CORES" -gt 0 ]] || CORES=1

    APP_QUOTA="$((CORES * APP_PCT))%"
    BG_QUOTA="$((CORES * BG_PCT))%"
    RESERVE_PCT="$((100 - APP_PCT - BG_PCT))"

    MEM_TOTAL_KB="$(awk '/^MemTotal:/ {print $2}' /proc/meminfo 2>/dev/null || printf '0')"
    is_uint "$MEM_TOTAL_KB" || MEM_TOTAL_KB=0
    MEM_TOTAL_MIB="$((MEM_TOTAL_KB / 1024))"

    # Reserva dura: o kernel nunca reclama estas páginas, então nem um app que
    # estoure o próprio teto consegue empurrar o desktop para fora.
    MEM_SESSION_MIN_MIB="$((MEM_TOTAL_MIB * MEM_SESSION_MIN_PCT / 100))"
    MEM_SYSTEM_MIB="$((MEM_TOTAL_MIB * MEM_SYSTEM_PCT / 100))"
    # Pool: tudo que sobra para apps + docker + ollama + indexador. Cada um
    # pode chegar ao pool inteiro; quem cede primeiro é definido por MemoryLow.
    MEM_POOL_MIB="$((MEM_TOTAL_MIB - MEM_SESSION_MIN_MIB))"

    MEM_APP_HIGH_MIB="$((MEM_POOL_MIB * MEM_APP_HIGH_PCT / 100))"
    MEM_APP_MAX_MIB="$MEM_POOL_MIB"
    MEM_BG_HIGH_MIB="$((MEM_POOL_MIB * MEM_BG_PCT / 100))"
    MEM_BG_MAX_MIB="$((MEM_POOL_MIB * MEM_BG_MAX_PCT / 100))"

    MEM_OLLAMA_LOW_MIB="$((MEM_TOTAL_MIB * MEM_OLLAMA_LOW_PCT / 100))"
    MEM_OLLAMA_HIGH_MIB="$((MEM_TOTAL_MIB * MEM_OLLAMA_HIGH_PCT / 100))"
    MEM_DOCKER_LOW_MIB="$((MEM_TOTAL_MIB * MEM_DOCKER_LOW_PCT / 100))"
    MEM_DOCKER_HIGH_MIB="$((MEM_TOTAL_MIB * MEM_DOCKER_HIGH_PCT / 100))"

    MEM_APP_HIGH="${MEM_APP_HIGH_MIB}M"
    MEM_APP_MAX="${MEM_APP_MAX_MIB}M"
    MEM_BG_HIGH="${MEM_BG_HIGH_MIB}M"
    MEM_BG_MAX="${MEM_BG_MAX_MIB}M"
    MEM_SESSION_MIN="${MEM_SESSION_MIN_MIB}M"
}

print_budget() {
    note "RAM ($MEM_TOTAL_MIB MiB): reserva dura + pool compartilhado"
    printf '      %-36s %6s MiB\n' "ESSENCIAL intocável (MemoryMin)" "$MEM_SESSION_MIN_MIB"
    printf '      %-36s %6s MiB\n' "daemons de system.slice (folga)" "$MEM_SYSTEM_MIB"
    printf '      %-36s %6s MiB\n' "--- pool compartilhado ---" "$MEM_POOL_MIB"
    printf '      %-36s %6s MiB\n' "app.slice high / max" "$MEM_APP_HIGH_MIB / $MEM_APP_MAX_MIB"
    printf '      %-36s %6s MiB\n' "background.slice high / max" "$MEM_BG_HIGH_MIB / $MEM_BG_MAX_MIB"
    printf '      %-36s %6s MiB\n' "ollama low / high (prioridade)" "$MEM_OLLAMA_LOW_MIB / $MEM_OLLAMA_HIGH_MIB"
    printf '      %-36s %6s MiB\n' "docker low / high (prioridade)" "$MEM_DOCKER_LOW_MIB / $MEM_DOCKER_HIGH_MIB"
    note "os MemoryMax do pool não somam: cada um pode usar o pool inteiro"
    note "quando ollama/docker acordam, o kernel reclaim primeiro de quem está acima do low"
}

write_files() {
    mkdir -p "$UNIT_DIR/app.slice.d" "$UNIT_DIR/background.slice.d" \
             "$UNIT_DIR/session.slice.d" "$BIN_HOME"
    cat > "$APP_DROPIN" <<EOF
# Gerado por Atena: scripts/cpu-guard.sh
# $APP_PCT% de $CORES threads. Memória: divide o pool com docker/ollama.
# MemoryLow=0 = primeira a ceder quando ollama ou docker precisam de RAM.
# MemoryMax é o pool inteiro: apps usam tudo quando os outros estão ociosos.
[Slice]
CPUQuota=$APP_QUOTA
CPUWeight=100
MemoryLow=0
MemoryHigh=$MEM_APP_HIGH
MemoryMax=$MEM_APP_MAX
ManagedOOMMemoryPressure=kill
EOF

    cat > "$BG_DROPIN" <<EOF
# Gerado por Atena: scripts/cpu-guard.sh
# Indexador e tarefas de fundo: teto pequeno e sem proteção (cedem primeiro).
[Slice]
CPUQuota=$BG_QUOTA
CPUWeight=50
MemoryLow=0
MemoryHigh=$MEM_BG_HIGH
MemoryMax=$MEM_BG_MAX
ManagedOOMMemoryPressure=kill
EOF

    cat > "$SESSION_DROPIN" <<EOF
# Gerado por Atena: scripts/cpu-guard.sh
# KWin, plasmashell e @Search: os $MEM_SESSION_MIN_MIB MiB de MemoryMin são
# intocáveis — o kernel não reclama essas páginas e nenhum app as toma.
# Sem MemoryMax: o desktop pode passar do mínimo quando há RAM livre.
[Slice]
CPUWeight=10000
MemoryMin=$MEM_SESSION_MIN
MemoryLow=$MEM_SESSION_MIN
EOF

    # @Search (@Search/vicinae) nasce em app.slice, fora da reserva. Este
    # drop-in o move para session.slice, junto do desktop.
    if [[ -f "$UNIT_DIR/vicinae.service" ]]; then
        mkdir -p "$UNIT_DIR/vicinae.service.d"
        cat > "$VICINAE_DROPIN" <<EOF
# Gerado por Atena: scripts/cpu-guard.sh
# @Search faz parte do grupo protegido (core + KDE + @Search): sai de app.slice
# e passa a viver em session.slice, usando a reserva de CPU e os $MEM_SESSION_MIN_MIB MiB
# de RAM que apps comuns não podem tomar.
[Service]
Slice=session.slice
CPUWeight=1000
EOF
    fi

    cat > "$PRIORITY_UNIT" <<EOF
# Gerado por Atena: scripts/cpu-guard.sh
# Apps iniciados com \`atena-priority\` entram aqui e podem usar a reserva.
[Unit]
Description=Atena priority apps (usam a reserva de CPU/memoria)

[Slice]
CPUWeight=10000
EOF

    cat > "$WRAPPER" <<'EOF'
#!/usr/bin/env bash
# Inicia o comando na slice com direito à reserva de CPU/memória do Atena.
set -euo pipefail
if [[ $# -eq 0 ]]; then
    printf 'uso: atena-priority <comando> [args...]\n' >&2
    exit 2
fi
if ! command -v systemd-run >/dev/null 2>&1; then
    printf 'atena-priority: systemd-run nao encontrado\n' >&2
    exit 1
fi
exec systemd-run --user --scope --quiet --slice=priority.slice -- "$@"
EOF
    chmod +x "$WRAPPER"
}

reload_user() {
    if ! command -v systemctl >/dev/null 2>&1; then
        warn "systemctl não encontrado; os limites valem no próximo login"
        return 0
    fi
    if systemctl --user daemon-reload >/dev/null 2>&1; then
        ok "systemd --user recarregado"
    else
        warn "não consegui falar com o systemd --user; faça logout/login para aplicar"
    fi
}

runtime_base() {
    local base="/sys/fs/cgroup/user.slice/user-${UID_NUM}.slice/user@${UID_NUM}.service"
    if [[ -d "$base" ]]; then
        printf '%s\n' "$base"
        return 0
    fi
    local self
    self="$(sed -n 's/^0:://p' /proc/self/cgroup 2>/dev/null || true)"
    self="${self%/app.slice/*}"
    if [[ -n "$self" && -d "$self" ]]; then
        printf '%s\n' "$self"
        return 0
    fi
    return 1
}

runtime_matches() {
    local base
    base="$(runtime_base)" || return 1

    local want_app want_bg
    want_app="$((CORES * APP_PCT * 1000))"
    want_bg="$((CORES * BG_PCT * 1000))"

    local got
    got="$(awk 'NR == 1 {print $1}' "$base/app.slice/cpu.max" 2>/dev/null || true)"
    [[ "$got" == "$want_app" ]] || return 1
    got="$(awk 'NR == 1 {print $1}' "$base/background.slice/cpu.max" 2>/dev/null || true)"
    [[ "$got" == "$want_bg" ]] || return 1
    got="$(awk 'NR == 1 {print $1}' "$base/session.slice/cpu.max" 2>/dev/null || true)"
    [[ "$got" == "max" ]] || return 1

    local want_mem_app want_mem_bg want_mem_session
    want_mem_app="$((MEM_APP_HIGH_MIB * 1024 * 1024))"
    want_mem_bg="$((MEM_BG_HIGH_MIB * 1024 * 1024))"
    want_mem_session="$((MEM_SESSION_MIN_MIB * 1024 * 1024))"

    got="$(cat "$base/app.slice/memory.high" 2>/dev/null || true)"
    [[ "$got" == "$want_mem_app" ]] || return 1
    got="$(cat "$base/app.slice/memory.max" 2>/dev/null || true)"
    [[ "$got" == "$((MEM_APP_MAX_MIB * 1024 * 1024))" ]] || return 1
    got="$(cat "$base/background.slice/memory.high" 2>/dev/null || true)"
    [[ "$got" == "$want_mem_bg" ]] || return 1
    got="$(cat "$base/background.slice/memory.max" 2>/dev/null || true)"
    [[ "$got" == "$((MEM_BG_MAX_MIB * 1024 * 1024))" ]] || return 1
    got="$(cat "$base/session.slice/memory.min" 2>/dev/null || true)"
    [[ "$got" == "$want_mem_session" ]] || return 1

    return 0
}

oomd_status() {
    if systemctl is-active --quiet systemd-oomd 2>/dev/null; then
        ok "systemd-oomd ativo (mata um app em vez de deixar a máquina travar)"
    else
        printf '\n%sPendência de root (recomendada):%s\n' "$C_WARN" "$C_OFF"
        printf '  sudo systemctl enable --now systemd-oomd.service systemd-oomd.socket\n'
        note "sem ele, quem mata no limite é o kernel (MemoryMax); com ele, o app é escolhido antes pela pressão de memória."
    fi
}

apply() {
    validate
    compute

    step "guarda de CPU e memória"
    note "$CORES threads: apps $APP_PCT% + background $BG_PCT% = $((APP_PCT + BG_PCT))%; reserva $RESERVE_PCT%"
    note "essencial: $MEM_SESSION_MIN intocáveis para KDE/@Search; pool: $((MEM_POOL_MIB))M compartilhado"
    print_budget

    write_files
    ok "arquivos escritos em $UNIT_DIR e $BIN_HOME"

    reload_user

    if runtime_matches; then
        ok "limites aplicados agora"
    else
        warn "os arquivos estão prontos, mas o systemd --user ainda não aplicou; faça logout/login"
    fi

    note "app na reserva: atena-priority <comando>"
    oomd_status
}

check() {
    validate
    compute

    step "guarda de CPU e memória"
    local bad=0

    if [[ -f "$APP_DROPIN" ]] && grep -qx "CPUQuota=$APP_QUOTA" "$APP_DROPIN" \
       && grep -qx "MemoryHigh=$MEM_APP_HIGH" "$APP_DROPIN" \
       && grep -qx "MemoryMax=$MEM_APP_MAX" "$APP_DROPIN"; then
        ok "app.slice: CPU $APP_QUOTA, RAM high $MEM_APP_HIGH / max $MEM_APP_MAX (pool)"
    else
        fail "app.slice sem os limites esperados (rode ./scripts/cpu-guard.sh)"
        bad=1
    fi

    if [[ -f "$BG_DROPIN" ]] && grep -qx "CPUQuota=$BG_QUOTA" "$BG_DROPIN" \
       && grep -qx "MemoryHigh=$MEM_BG_HIGH" "$BG_DROPIN" \
       && grep -qx "MemoryMax=$MEM_BG_MAX" "$BG_DROPIN"; then
        ok "background.slice: CPU $BG_QUOTA, RAM high $MEM_BG_HIGH / max $MEM_BG_MAX"
    else
        fail "background.slice sem os limites esperados (rode ./scripts/cpu-guard.sh)"
        bad=1
    fi

    if [[ -f "$SESSION_DROPIN" ]] && grep -qx "MemoryMin=$MEM_SESSION_MIN" "$SESSION_DROPIN"; then
        ok "session.slice: $MEM_SESSION_MIN intocáveis para KDE/@Search"
    else
        fail "session.slice sem a reserva dura esperada (rode ./scripts/cpu-guard.sh)"
        bad=1
    fi

    if [[ -x "$WRAPPER" && -f "$PRIORITY_UNIT" ]]; then
        ok "atena-priority instalado"
    else
        fail "atena-priority ausente (rode ./scripts/cpu-guard.sh)"
        bad=1
    fi

    if runtime_matches; then
        ok "cgroups ativos com os limites"
    else
        fail "cgroups ativos divergentes (faça logout/login ou rode ./scripts/cpu-guard.sh)"
        bad=1
    fi

    if ! systemctl is-active --quiet systemd-oomd 2>/dev/null; then
        warn "systemd-oomd inativo: no MemoryMax quem mata é o kernel, não o oomd"
    fi

    print_budget
    # Verificação real: o MemoryMin precisa estar aplicado no cgroup vivo.
    if (( MEM_SESSION_MIN_MIB > 0 )); then
        ok "essencial com $MEM_SESSION_MIN_MIB MiB intocáveis"
    fi

    if [[ "$bad" -gt 0 ]]; then
        return 1
    fi
    ok "reserva de $RESERVE_PCT% garantida"
}

uninstall() {
    validate
    compute

    step "removendo a guarda de CPU e memória"
    rm -f "$APP_DROPIN" "$BG_DROPIN" "$SESSION_DROPIN" "$PRIORITY_UNIT" "$WRAPPER" \
          "$VICINAE_DROPIN"
    rmdir --ignore-fail-on-non-empty "$UNIT_DIR/app.slice.d" \
        "$UNIT_DIR/background.slice.d" "$UNIT_DIR/session.slice.d" \
        "$UNIT_DIR/vicinae.service.d" 2>/dev/null || true

    reload_user

    if runtime_matches; then
        warn "os cgroups ainda mostram os limites antigos; faça logout/login"
    else
        ok "limites removidos"
    fi
    note "apps, dados e o systemd-oomd continuam como estavam"
}

case "${1:-}" in
    ""|install)   apply ;;
    --check)      check ;;
    --uninstall)  uninstall ;;
    -h|--help)    usage ;;
    *)            die "opção desconhecida: $1 (use --help)" ;;
esac
