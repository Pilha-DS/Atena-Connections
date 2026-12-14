#!/usr/bin/env bash
#
# Guarda de memória de nível de sistema (precisa de root).
#
# Complementa scripts/cpu-guard.sh, que só alcança app.slice e
# background.slice. Containers Docker rodam em system.slice, fora do
# alcance dele: em 25/11 um worker chegou a 17,9 GB, encheu a swap de
# 4 GB e disparou um OOM global que derrubou a sessão.
#
#   sudo ./scripts/atena-host-guard.sh              aplica (reinicia o docker)
#   sudo ./scripts/atena-host-guard.sh --check      confere; sai 1 se divergir
#   sudo ./scripts/atena-host-guard.sh --no-restart aplica sem reiniciar serviços
#   sudo ./scripts/atena-host-guard.sh --uninstall  desfaz
#
# O que faz:
#   1. cria atena-docker.slice com teto de memória e põe os containers nela
#      (via cgroup-parent no /etc/docker/daemon.json, preservando o resto);
#   2. põe teto no ollama.service, que roda em system.slice sem limite e,
#      carregando um modelo grande, toma vários GB da reserva do sistema;
#      e fixa OLLAMA_KEEP_ALIVE=5m com um modelo por vez, para o modelo de voz
#      não segurar 3,3 GB de VRAM entre conversas;
#   3. aumenta a swap zram de 4 GB para min(ram/2, 12 GB) por drop-in do
#      zram-generator — 4 GB não sustentam 31 GB de RAM.
#
# Os tetos de docker e ollama vêm de ATENA_MEM_DOCKER_MAX_PCT e
# ATENA_MEM_OLLAMA_MAX_PCT em ~/.config/atena/cpu-guard.conf (do usuário que
# chamou o sudo), para a soma de todos os tetos caber na RAM — confira com
# ./scripts/cpu-guard.sh --check.
#
set -euo pipefail

SLICE_NAME="atena-docker.slice"
SLICE_FILE="/etc/systemd/system/$SLICE_NAME"
SLICE_PARENT_NAME="atena.slice"
SLICE_PARENT_FILE="/etc/systemd/system/$SLICE_PARENT_NAME"
DOCKER_JSON="/etc/docker/daemon.json"
ZRAM_DROPIN="/etc/systemd/zram-generator.conf.d/atena.conf"
BACKUP_DIR="/var/lib/atena-host-guard"
OLLAMA_DROPIN="/etc/systemd/system/ollama.service.d/90-atena-mem.conf"
OLLAMA_VRAM_DROPIN="/etc/systemd/system/ollama.service.d/95-atena-vram.conf"
OLLAMA_UNIT="ollama.service"

DOCKER_MEM_LOW="${ATENA_DOCKER_MEM_LOW:-}"
DOCKER_MEM_MAX="${ATENA_DOCKER_MEM_MAX:-}"
DOCKER_MEM_HIGH="${ATENA_DOCKER_MEM_HIGH:-}"
OLLAMA_MEM_LOW="${ATENA_OLLAMA_MEM_LOW:-}"
OLLAMA_MEM_MAX="${ATENA_OLLAMA_MEM_MAX:-}"
OLLAMA_MEM_HIGH="${ATENA_OLLAMA_MEM_HIGH:-}"
ZRAM_SIZE="${ATENA_ZRAM_SIZE:-min(ram / 2, 12288)}"

# O orçamento de RAM é decidido em ~/.config/atena/cpu-guard.conf, que o
# cpu-guard.sh usa para as slices do usuário. Aqui só lemos os percentuais de
# docker e ollama daquele arquivo (sem `source`: é arquivo do usuário e este
# script roda como root) para os tetos fecharem com o resto do sistema.
USER_CONF="${ATENA_USER_CONF:-}"
if [[ -z "$USER_CONF" && -n "${SUDO_USER:-}" && "$SUDO_USER" != "root" ]]; then
    home="$(getent passwd "$SUDO_USER" | cut -d: -f6 || true)"
    [[ -n "$home" ]] && USER_CONF="$home/.config/atena/cpu-guard.conf"
fi

conf_pct() {
    local key="$1" def="$2" val=""
    if [[ -n "$USER_CONF" && -r "$USER_CONF" ]]; then
        val="$(grep -E "^[[:space:]]*${key}[[:space:]]*=" "$USER_CONF" 2>/dev/null \
               | tail -1 | sed -E 's/^[^=]*=[[:space:]]*//; s/[[:space:]]*#.*$//')"
    fi
    [[ "$val" =~ ^[0-9]+$ ]] || val="$def"
    printf '%s' "$val"
}

mem_mib() { awk '/^MemTotal:/ {printf "%d", $2/1024; exit}' /proc/meminfo; }
pct_to_mib() { local total; total="$(mem_mib)"; printf '%d' "$(( total * $1 / 100 ))"; }

MEM_TOTAL_MIB="$(mem_mib)"
DOCKER_LOW_PCT="$(conf_pct ATENA_MEM_DOCKER_LOW_PCT 6)"
DOCKER_HIGH_PCT="$(conf_pct ATENA_MEM_DOCKER_HIGH_PCT 26)"
OLLAMA_LOW_PCT="$(conf_pct ATENA_MEM_OLLAMA_LOW_PCT 3)"
OLLAMA_HIGH_PCT="$(conf_pct ATENA_MEM_OLLAMA_HIGH_PCT 26)"
SESSION_MIN_PCT="$(conf_pct ATENA_MEM_SESSION_MIN_PCT 19)"

# Pool = RAM menos a reserva dura do essencial. Docker e ollama podem usar o
# pool inteiro: o MemoryLow é que dá prioridade a eles sobre os apps.
MEM_POOL_MIB="$(( MEM_TOTAL_MIB - (MEM_TOTAL_MIB * SESSION_MIN_PCT / 100) ))"

if [[ -z "$DOCKER_MEM_LOW" ]]; then
    DOCKER_MEM_LOW="$(pct_to_mib "$DOCKER_LOW_PCT")M"
fi
if [[ -z "$DOCKER_MEM_HIGH" ]]; then
    DOCKER_MEM_HIGH="$(pct_to_mib "$DOCKER_HIGH_PCT")M"
fi
if [[ -z "$DOCKER_MEM_MAX" ]]; then
    DOCKER_MEM_MAX="${MEM_POOL_MIB}M"
fi
if [[ -z "$OLLAMA_MEM_LOW" ]]; then
    OLLAMA_MEM_LOW="$(pct_to_mib "$OLLAMA_LOW_PCT")M"
fi
if [[ -z "$OLLAMA_MEM_HIGH" ]]; then
    OLLAMA_MEM_HIGH="$(pct_to_mib "$OLLAMA_HIGH_PCT")M"
fi
if [[ -z "$OLLAMA_MEM_MAX" ]]; then
    OLLAMA_MEM_MAX="${MEM_POOL_MIB}M"
fi

# MemoryLow da slice pai: soma das prioridades dos filhos, para valer no nível
# da raiz contra user.slice (onde vivem os apps).
PARENT_MEM_LOW="$(( $(pct_to_mib "$DOCKER_LOW_PCT") + $(pct_to_mib "$OLLAMA_LOW_PCT") ))M"

MODE="install"
RESTART=1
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
}

require_root() {
    [[ $EUID -eq 0 ]] || die "precisa de root: sudo $0 $*"
}

has_docker() { command -v docker >/dev/null 2>&1 && [[ -d /etc/docker ]]; }

has_zram_generator() { [[ -e /usr/lib/systemd/system/zram-generator.conf ]] || command -v zramctl >/dev/null 2>&1; }

backup_once() {
    local src="$1" name="$2"
    [[ -e "$src" ]] || return 0
    mkdir -p "$BACKUP_DIR"
    if [[ ! -e "$BACKUP_DIR/$name" ]]; then
        cp -a "$src" "$BACKUP_DIR/$name"
        note "backup de $src em $BACKUP_DIR/$name"
    fi
}

# ---------------------------------------------------------------------------
# Slice pai: atena.slice agrupa docker + ollama
# ---------------------------------------------------------------------------
# memory.low só ordena IRMÃOS. Ollama em system.slice e docker em
# atena-docker.slice competiriam com user.slice por caminhos diferentes, e o
# low de cada um não valeria contra os apps. Com os dois dentro de atena.slice,
# o low agregado da slice protege o conjunto no nível da raiz e os lows
# internos ordenam docker x ollama.
write_parent_slice() {
    cat > "$SLICE_PARENT_FILE" <<EOF
# Gerado por Atena: scripts/atena-host-guard.sh
# Slice pai de docker e ollama. O MemoryLow agregado dá prioridade a estes
# serviços sobre user.slice (apps) quando ambos competem por RAM.
[Unit]
Description=Servicos Atena com prioridade de memoria (docker, ollama)
Before=slices.target

[Slice]
MemoryLow=$PARENT_MEM_LOW
MemoryMax=$DOCKER_MEM_MAX
EOF
}

# ---------------------------------------------------------------------------
# Docker: slice própria para os containers
# ---------------------------------------------------------------------------

write_slice() {
    cat > "$SLICE_FILE" <<EOF
# Gerado por Atena: scripts/atena-host-guard.sh
# Containers Docker ficam nesta slice para terem teto de memória.
# MemoryLow=prioridade contra os apps; MemoryHigh=freio; MemoryMax=pool.
[Unit]
Description=Containers Docker (pool de memoria do Atena)
Before=slices.target

[Slice]
MemoryLow=$DOCKER_MEM_LOW
MemoryHigh=$DOCKER_MEM_HIGH
MemoryMax=$DOCKER_MEM_MAX
EOF
}

json_has_parent() {
    python3 - "$DOCKER_JSON" "$SLICE_NAME" <<'PY' 2>/dev/null
import json, os, sys
path, want = sys.argv[1], sys.argv[2]
if not os.path.exists(path) or os.path.getsize(path) == 0:
    sys.exit(1)
with open(path) as f:
    data = json.load(f)
sys.exit(0 if data.get("cgroup-parent") == want else 1)
PY
}

set_json_parent() {
    python3 - "$DOCKER_JSON" "$SLICE_NAME" <<'PY'
import json, os, sys
path, want = sys.argv[1], sys.argv[2]
data = {}
if os.path.exists(path) and os.path.getsize(path) > 0:
    with open(path) as f:
        data = json.load(f)
data["cgroup-parent"] = want
tmp = path + ".tmp"
with open(tmp, "w") as f:
    json.dump(data, f, indent=4)
    f.write("\n")
json.load(open(tmp))  # valida antes de trocar
os.replace(tmp, path)
PY
}

del_json_parent() {
    python3 - "$DOCKER_JSON" <<'PY'
import json, os, sys
path = sys.argv[1]
if not os.path.exists(path) or os.path.getsize(path) == 0:
    sys.exit(0)
with open(path) as f:
    data = json.load(f)
data.pop("cgroup-parent", None)
tmp = path + ".tmp"
with open(tmp, "w") as f:
    json.dump(data, f, indent=4)
    f.write("\n")
json.load(open(tmp))
os.replace(tmp, path)
PY
}

container_cgroup() {
    local pid
    pid="$(docker inspect -f '{{.State.Pid}}' "$1" 2>/dev/null || true)"
    [[ -n "$pid" && "$pid" != "0" ]] || return 1
    sed -n 's/^0:://p' "/proc/$pid/cgroup" 2>/dev/null
}

install_docker() {
    step "containers Docker (teto de $DOCKER_MEM_MAX)"
    if ! has_docker; then
        warn "docker não encontrado; pulando"
        return 0
    fi

    write_parent_slice
    ok "slice $SLICE_PARENT_NAME criada (low agregado $PARENT_MEM_LOW)"

    write_slice
    ok "slice $SLICE_NAME criada (low $DOCKER_MEM_LOW / high $DOCKER_MEM_HIGH / max = pool)"

    backup_once "$DOCKER_JSON" "daemon.json"
    set_json_parent
    ok "$DOCKER_JSON: cgroup-parent=$SLICE_NAME (resto preservado)"

    systemctl daemon-reload
    if [[ "$RESTART" -eq 1 ]]; then
        note "reiniciando o docker (os containers sobem de novo; volumes intactos)"
        systemctl restart docker
        ok "docker reiniciado"
    else
        warn "--no-restart: os containers só entram na slice no próximo restart do docker"
    fi
}

check_docker() {
    if ! has_docker; then
        note "docker ausente"
        return 0
    fi
    local bad=0
    if [[ -f "$SLICE_PARENT_FILE" ]] && grep -qx "MemoryLow=$PARENT_MEM_LOW" "$SLICE_PARENT_FILE"; then
        ok "slice $SLICE_PARENT_NAME (low agregado $PARENT_MEM_LOW)"
    else
        fail "slice $SLICE_PARENT_NAME ausente ou com low diferente"
        bad=1
    fi
    if [[ -f "$SLICE_FILE" ]] && grep -qx "MemoryMax=$DOCKER_MEM_MAX" "$SLICE_FILE" \
       && grep -qx "MemoryLow=$DOCKER_MEM_LOW" "$SLICE_FILE"; then
        ok "slice $SLICE_NAME (low $DOCKER_MEM_LOW / high $DOCKER_MEM_HIGH / max $DOCKER_MEM_MAX)"
    else
        fail "slice $SLICE_NAME ausente ou com limites diferentes"
        bad=1
    fi
    if json_has_parent; then
        ok "$DOCKER_JSON aponta para $SLICE_NAME"
    else
        fail "$DOCKER_JSON sem cgroup-parent=$SLICE_NAME"
        bad=1
    fi

    local name cg lives=0 outside=0
    for name in $(docker ps --format '{{.Names}}' 2>/dev/null); do
        cg="$(container_cgroup "$name" || true)"
        [[ -n "$cg" ]] || continue
        lives=$((lives + 1))
        [[ "$cg" == *"/$SLICE_NAME/"* || "$cg" == *"/$SLICE_NAME" ]] || outside=$((outside + 1))
    done
    if [[ "$lives" -eq 0 ]]; then
        note "nenhum container em execução para conferir"
    elif [[ "$outside" -eq 0 ]]; then
        ok "$lives container(s) dentro de $SLICE_NAME"
    else
        fail "$outside de $lives container(s) ainda fora da slice (reinicie o docker)"
        bad=1
    fi

    if [[ "$bad" -gt 0 ]]; then
        return 1
    fi
}

uninstall_docker() {
    step "removendo o teto dos containers"
    if has_docker && [[ -f "$DOCKER_JSON" ]]; then
        backup_once "$DOCKER_JSON" "daemon.json"
        del_json_parent
        ok "cgroup-parent removido de $DOCKER_JSON"
    fi
    rm -f "$SLICE_FILE" "$SLICE_PARENT_FILE"
    systemctl daemon-reload
    if has_docker && [[ "$RESTART" -eq 1 ]]; then
        systemctl restart docker || warn "restart do docker falhou"
        ok "docker reiniciado sem o teto"
    else
        warn "os containers voltam a rodar sem teto no próximo restart do docker"
    fi
}

# ---------------------------------------------------------------------------
# Ollama: teto de memória
# ---------------------------------------------------------------------------

ollama_exists() { systemctl list-unit-files "$OLLAMA_UNIT" >/dev/null 2>&1 && [[ -n "$(systemctl list-unit-files "$OLLAMA_UNIT" --no-legend 2>/dev/null)" ]]; }

install_ollama() {
    step "ollama (low $OLLAMA_MEM_LOW / high $OLLAMA_MEM_HIGH)"
    if ! ollama_exists; then
        warn "$OLLAMA_UNIT não existe; pulando"
        return 0
    fi
    # A slice pai é criada pelo install_docker, mas o ollama depende dela para
    # ter prioridade. Garante aqui também, caso só o ollama exista.
    if [[ ! -f "$SLICE_PARENT_FILE" ]]; then
        write_parent_slice
        ok "slice $SLICE_PARENT_NAME criada (low agregado $PARENT_MEM_LOW)"
    fi
    mkdir -p "$(dirname "$OLLAMA_DROPIN")"
    cat > "$OLLAMA_DROPIN" <<EOF
# Gerado por Atena: scripts/atena-host-guard.sh
# O ollama sai de system.slice e entra em atena.slice, junto do docker: só
# assim o MemoryLow dele vale contra os apps (low só ordena irmãos).
# MemoryLow = prioridade sobre os apps (que têm low=0). MemoryHigh = freio
# antes de chegar ao pool inteiro.
[Service]
Slice=$SLICE_PARENT_NAME
MemoryLow=$OLLAMA_MEM_LOW
MemoryHigh=$OLLAMA_MEM_HIGH
MemoryMax=$OLLAMA_MEM_MAX
EOF
    ok "drop-in $OLLAMA_DROPIN criado"

    # O modelo de voz local não precisa morar na GPU entre conversas. O
    # cliente manda keep_alive próprio por requisição, então o padrão do
    # servidor só vale para quem não manda nada; fixar aqui deixa o comportamento
    # igual para todo cliente. Um runner por vez evita que um segundo modelo
    # abra outro processo e estoure a VRAM de 8 GB.
    cat > "$OLLAMA_VRAM_DROPIN" <<EOF
# Gerado por Atena: scripts/atena-host-guard.sh
# Sem conversa, modelo carregado é VRAM parada: 5 min sem uso e o Ollama
# devolve os ~3,3 GB do modelo de voz. Um modelo carregado por vez.
[Service]
Environment="OLLAMA_KEEP_ALIVE=5m"
Environment="OLLAMA_MAX_LOADED_MODELS=1"
EOF
    ok "drop-in $OLLAMA_VRAM_DROPIN criado"

    if [[ "$RESTART" -eq 1 ]]; then
        systemctl daemon-reload
        systemctl restart "$OLLAMA_UNIT" 2>/dev/null || warn "restart do $OLLAMA_UNIT falhou"
        if systemctl is-active --quiet "$OLLAMA_UNIT"; then
            ok "ollama reiniciado com o teto"
        else
            note "ollama não estava ativo; o teto vale quando subir"
        fi
    else
        warn "--no-restart: o teto do ollama vale no próximo restart do serviço"
    fi
}

check_ollama() {
    if ! ollama_exists; then
        note "ollama ausente"
        return 0
    fi
    if [[ -f "$OLLAMA_DROPIN" ]] && grep -qx "MemoryMax=$OLLAMA_MEM_MAX" "$OLLAMA_DROPIN" \
       && grep -qx "MemoryLow=$OLLAMA_MEM_LOW" "$OLLAMA_DROPIN"; then
        ok "ollama: low $OLLAMA_MEM_LOW / high $OLLAMA_MEM_HIGH / max $OLLAMA_MEM_MAX"
    else
        fail "ollama sem os limites esperados"
        return 1
    fi
    if [[ -f "$OLLAMA_VRAM_DROPIN" ]] \
       && grep -qx 'Environment="OLLAMA_KEEP_ALIVE=5m"' "$OLLAMA_VRAM_DROPIN" \
       && grep -qx 'Environment="OLLAMA_MAX_LOADED_MODELS=1"' "$OLLAMA_VRAM_DROPIN"; then
        ok "ollama: keep_alive 5m / um modelo carregado por vez"
    else
        fail "ollama sem keep_alive/limite de modelos (VRAM fica presa entre conversas)"
        return 1
    fi
}

uninstall_ollama() {
    step "removendo o teto do ollama"
    rm -f "$OLLAMA_DROPIN" "$OLLAMA_VRAM_DROPIN"
    rmdir --ignore-fail-on-non-empty "$(dirname "$OLLAMA_DROPIN")" 2>/dev/null || true
    systemctl daemon-reload
    systemctl restart "$OLLAMA_UNIT" 2>/dev/null || true
    ok "teto do ollama removido"
}

# ---------------------------------------------------------------------------
# zram: swap maior
# ---------------------------------------------------------------------------

install_zram() {
    step "swap zram ($ZRAM_SIZE)"
    if ! has_zram_generator; then
        warn "zram-generator não encontrado; pulando"
        return 0
    fi
    mkdir -p "$(dirname "$ZRAM_DROPIN")"
    cat > "$ZRAM_DROPIN" <<EOF
# Gerado por Atena: scripts/atena-host-guard.sh
# 4 GB de swap não sustentam 31 GB de RAM: num pico o OOM vem antes.
[zram0]
zram-size = $ZRAM_SIZE
EOF
    ok "drop-in $ZRAM_DROPIN criado"

    if [[ "$RESTART" -eq 1 ]]; then
        swapoff /dev/zram0 2>/dev/null || true
        systemctl daemon-reload
        systemctl restart systemd-zram-setup@zram0.service || warn "restart do zram falhou"
        systemctl restart swap.target 2>/dev/null || true
        if swapon --show=NAME --noheadings 2>/dev/null | grep -qx '/dev/zram0'; then
            ok "zram ativa: $(zramctl --output DISKSIZE --noheadings /dev/zram0 | tr -d ' ')"
        else
            warn "zram não voltou; confira: systemctl status systemd-zram-setup@zram0.service"
        fi
    else
        warn "--no-restart: a zram nova vale no próximo boot"
    fi
}

check_zram() {
    if [[ ! -f "$ZRAM_DROPIN" ]]; then
        fail "drop-in do zram ausente"
        return 1
    fi
    if grep -q '^zram-size' "$ZRAM_DROPIN"; then
        ok "zram configurada: $(sed -n 's/^zram-size *= *//p' "$ZRAM_DROPIN")"
    else
        fail "drop-in do zram sem zram-size"
        return 1
    fi
    local disksize
    disksize="$(zramctl --bytes --noheadings --output DISKSIZE /dev/zram0 2>/dev/null || echo 0)"
    if [[ "$disksize" -gt 8589934592 ]]; then
        ok "zram ativa com $((disksize / 1024 / 1024 / 1024)) GB"
    else
        warn "zram ativa com $((disksize / 1024 / 1024 / 1024)) GB (esperado > 8 GB)"
    fi
}

uninstall_zram() {
    step "voltando a zram ao padrão"
    rm -f "$ZRAM_DROPIN"
    swapoff /dev/zram0 2>/dev/null || true
    systemctl daemon-reload
    systemctl restart systemd-zram-setup@zram0.service 2>/dev/null || true
    systemctl restart swap.target 2>/dev/null || true
    ok "drop-in removido (o padrão do zram-generator volta a valer)"
}

# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------

while [[ $# -gt 0 ]]; do
    case "$1" in
        --check)      MODE="check" ;;
        --uninstall)  MODE="uninstall" ;;
        --no-restart) RESTART=0 ;;
        -h|--help)    usage; exit 0 ;;
        *)            die "opção desconhecida: $1 (use --help)" ;;
    esac
    shift
done

require_root "$@"

case "$MODE" in
    install)
        install_docker
        install_ollama
        install_zram
        step "resumo"
        note "containers: low $DOCKER_MEM_LOW / high $DOCKER_MEM_HIGH / max $DOCKER_MEM_MAX (pool)"
        note "ollama: low $OLLAMA_MEM_LOW / high $OLLAMA_MEM_HIGH / max $OLLAMA_MEM_MAX (pool)"
        note "zram: $ZRAM_SIZE"
        note "os max não somam: cada um pode usar o pool; low define quem cede primeiro"
        note "para conferir: sudo $0 --check"
        ;;
    check)
        step "guarda de nível de sistema"
        bad=0
        check_docker || bad=1
        check_ollama || bad=1
        check_zram || bad=1
        if [[ "$bad" -gt 0 ]]; then
            exit 1
        fi
        ok "tudo conforme"
        ;;
    uninstall)
        uninstall_docker
        uninstall_ollama
        uninstall_zram
        ok "configuração removida (nada de dados foi apagado)"
        ;;
esac
