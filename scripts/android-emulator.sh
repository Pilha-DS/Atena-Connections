#!/usr/bin/env bash
#
# Emulador Android para testar os apps do monorepo.
#
#   ./scripts/android-emulator.sh setup              instala emulador + imagem e cria o AVD
#   ./scripts/android-emulator.sh start              sobe o emulador e espera o boot
#   ./scripts/android-emulator.sh stop               desliga o emulador
#   ./scripts/android-emulator.sh status             mostra AVD e aparelhos conectados
#   ./scripts/android-emulator.sh install <apk...>   instala um ou mais APKs no emulador
#   ./scripts/android-emulator.sh coloros on         ativa o perfil pior caso (tipo ColorOS)
#   ./scripts/android-emulator.sh coloros off        desfaz o perfil e volta ao Android padrão
#   ./scripts/android-emulator.sh coloros status     mostra o estado do perfil
#   ./scripts/android-emulator.sh uninstall          remove o AVD e os pacotes do emulador
#
# Requisitos: Android SDK em $ANDROID_HOME (ou ~/Android/Sdk), KVM e
# cmdline-tools. O AVD usa API 36 (google_apis, x86_64), compatível com os
# apps do monorepo (targetSdk 35/36).
#
# O perfil "coloros" aproxima o emulador do pior caso de ROMs agressivas
# (ColorOS/OxygenOS): apps nossos sem stand-by, sem run em background,
# com Doze rápido, freezer, teto de 1 processo em cache/phantom e
# force-stop quando a tela apaga (watchdog no host). Fica gravado em
# ~/.local/state/atena/coloros-worst-case.enabled e é reaplicado no start e
# no install até rodar "coloros off".
#
# Variáveis opcionais:
#   ATENA_AVD                    nome do AVD (padrão: Atena_API_36)
#   ATENA_EMULATOR_HEADLESS=1    sobe sem janela
#   ATENA_APK_OUT                pasta de APKs usada no exemplo do install
#   ATENA_COLOROS_WATCHDOG=0     sobe o perfil ColorOS sem o watchdog de tela
#
set -euo pipefail

SCRIPT_PATH="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)/$(basename -- "${BASH_SOURCE[0]}")"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
AVD_NAME="${ATENA_AVD:-Atena_API_36}"
AVD_DIR="${HOME}/.android/avd"
SYSTEM_IMAGE="${ATENA_SYSTEM_IMAGE:-system-images;android-36;google_apis;x86_64}"
IMAGE_DIR="$SDK/system-images/android-36/google_apis/x86_64"
DEVICE_PROFILE="${ATENA_AVD_DEVICE:-pixel_6}"
APK_DIR="${ATENA_APK_OUT:-$HOME/Downloads/atena-apks}"
STATE_DIR="${XDG_STATE_HOME:-$HOME/.local/state}/atena"
LOG_FILE="$STATE_DIR/emulator.log"
WATCHDOG_PID="$STATE_DIR/coloros-watchdog.pid"
WATCHDOG_LOG="$STATE_DIR/coloros-watchdog.log"
COLOROS_MARKER="$STATE_DIR/coloros-worst-case.enabled"

# Pacotes dos apps do monorepo (release e debug).
TARGET_PATTERN='^(com\.openappslabs\.|dev\.openappslabs\.|org\.fossify\.calendar)'
TARGET_PACKAGES=()
COLOROS_IDLE_CONSTANTS='light_after_inactive_to=1000,light_pre_idle_to=1000,light_idle_to=5000,light_idle_maintenance_min_budget=1000,light_idle_maintenance_max_budget=5000,inactive_to=1000,idle_after_inactive_to=1000,idle_to=5000,max_idle_to=5000,idle_maintenance_window=1000,idle_maintenance_min_budget=1000,idle_maintenance_max_budget=5000,min_time_to_alarm=60000,min_light_maintenance_time=1000,min_deep_maintenance_time=1000'

EMULATOR="$SDK/emulator/emulator"
ADB="$SDK/platform-tools/adb"
SDKMANAGER="$SDK/cmdline-tools/latest/bin/sdkmanager"
AVDMANAGER="$SDK/cmdline-tools/latest/bin/avdmanager"

die() {
    printf 'erro: %s\n' "$*" >&2
    exit 1
}

require_sdk() {
    [[ -d "$SDK" ]] || die "Android SDK não encontrado em $SDK (defina ANDROID_HOME)"
    [[ -x "$ADB" ]] || die "adb não encontrado em $ADB (instale platform-tools)"
    [[ -x "$SDKMANAGER" ]] || die "sdkmanager não encontrado em $SDKMANAGER"
    [[ -x "$AVDMANAGER" ]] || die "avdmanager não encontrado em $AVDMANAGER"
}

# sdkmanager lê "y" para os licenciamentos. Sob pipefail o SIGPIPE do yes vira
# falha falsa quando o sdkmanager para de ler antes; por isso o pipefail sai
# só durante o pipe e o código real fica com o sdkmanager.
run_with_yes() {
    local rc=0
    set +o pipefail
    yes | "$@" >/dev/null 2>&1 || rc=$?
    set -o pipefail
    return "$rc"
}

set_config() {
    local cfg="$1" key="$2" value="$3"
    if grep -q "^${key}=" "$cfg"; then
        sed -i "s|^${key}=.*|${key}=${value}|" "$cfg"
    else
        printf '%s=%s\n' "$key" "$value" >>"$cfg"
    fi
}

tune_avd() {
    local cfg="$AVD_DIR/${AVD_NAME}.avd/config.ini"
    set_config "$cfg" hw.gpu.enabled yes
    set_config "$cfg" hw.gpu.mode auto
    set_config "$cfg" hw.ramSize 4096M
    set_config "$cfg" vm.heapSize 512M
    set_config "$cfg" hw.keyboard yes
    set_config "$cfg" disk.dataPartition.size 6G
}

ensure_setup() {
    require_sdk
    local changed=0

    if [[ ! -x "$EMULATOR" ]]; then
        printf 'instalando pacote emulator...\n'
        run_with_yes "$SDKMANAGER" --licenses || die "não consegui aceitar as licenças do SDK"
        "$SDKMANAGER" "emulator" || die "falha ao instalar o emulador"
        changed=1
    fi

    if [[ ! -d "$IMAGE_DIR" ]]; then
        printf 'instalando imagem %s...\n' "$SYSTEM_IMAGE"
        run_with_yes "$SDKMANAGER" --licenses || die "não consegui aceitar as licenças do SDK"
        "$SDKMANAGER" "$SYSTEM_IMAGE" || die "falha ao instalar a imagem de sistema"
        changed=1
    fi

    if [[ ! -f "$AVD_DIR/${AVD_NAME}.avd/config.ini" ]]; then
        printf 'criando AVD %s...\n' "$AVD_NAME"
        echo no | "$AVDMANAGER" create avd -n "$AVD_NAME" -k "$SYSTEM_IMAGE" \
            -d "$DEVICE_PROFILE" --force >/dev/null || die "falha ao criar o AVD $AVD_NAME"
        tune_avd
        changed=1
    fi

    if [[ "$changed" -eq 0 ]]; then
        printf 'emulador e AVD %s já prontos\n' "$AVD_NAME"
    fi
}

emulator_serial() {
    "$ADB" devices 2>/dev/null | awk '/^emulator-[0-9]+[[:space:]]/{print $1; exit}'
}

avd_process_running() {
    pgrep -f "qemu-system.*-avd ${AVD_NAME}( |$)" >/dev/null 2>&1
}

wait_boot() {
    local timeout_s="${1:-300}" elapsed=0 serial=""
    while [[ "$elapsed" -lt "$timeout_s" ]]; do
        serial="$(emulator_serial || true)"
        if [[ -n "$serial" ]]; then
            if [[ "$("$ADB" -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == "1" ]]; then
                printf 'emulador pronto em %s (boot em %ss)\n' "$serial" "$elapsed"
                return 0
            fi
        elif [[ "$elapsed" -ge 10 ]] && ! avd_process_running; then
            die "o emulador encerrou antes do boot (veja $LOG_FILE)"
        fi
        sleep 2
        elapsed=$((elapsed + 2))
    done
    die "o emulador não concluiu o boot em ${timeout_s}s (veja $LOG_FILE)"
}

coloros_enabled() {
    [[ -f "$COLOROS_MARKER" ]]
}

target_packages() {
    local serial="$1"
    "$ADB" -s "$serial" shell pm list packages 2>/dev/null \
        | tr -d '\r' | sed 's/^package://' | grep -E "$TARGET_PATTERN" || true
}

apply_coloros_device() {
    local serial="$1" sh=()
    sh=("$ADB" -s "$serial" shell)
    "${sh[@]}" settings put global always_finish_activities 1
    "${sh[@]}" settings put global app_standby_enabled 1
    "${sh[@]}" settings put global settings_enable_monitor_phantom_procs 1
    "${sh[@]}" settings put global device_idle_constants "$COLOROS_IDLE_CONSTANTS"
    "${sh[@]}" device_config put activity_manager max_phantom_processes 1
    "${sh[@]}" device_config put activity_manager max_cached_processes 1
    "${sh[@]}" device_config put activity_manager_native_boot use_freezer true
}

apply_coloros_package() {
    local serial="$1" pkg="$2" sh=()
    sh=("$ADB" -s "$serial" shell)
    "${sh[@]}" am set-bg-restriction-level --user 0 "$pkg" restricted_bucket
    "${sh[@]}" am set-standby-bucket "$pkg" restricted
    "${sh[@]}" cmd appops set "$pkg" RUN_ANY_IN_BACKGROUND ignore
    "${sh[@]}" cmd appops set "$pkg" RUN_IN_BACKGROUND ignore
    "${sh[@]}" dumpsys deviceidle whitelist "-$pkg" >/dev/null 2>&1 || true
}

load_target_packages() {
    local serial="$1"
    mapfile -t TARGET_PACKAGES < <(target_packages "$serial")
}

apply_coloros_all() {
    local serial="$1" pkg
    apply_coloros_device "$serial"
    load_target_packages "$serial"
    for pkg in "${TARGET_PACKAGES[@]}"; do
        [[ -n "$pkg" ]] || continue
        apply_coloros_package "$serial" "$pkg"
    done
}

revert_coloros_all() {
    local serial="$1" pkg sh=()
    sh=("$ADB" -s "$serial" shell)
    "${sh[@]}" settings put global always_finish_activities 0
    "${sh[@]}" settings delete global device_idle_constants >/dev/null 2>&1 || true
    "${sh[@]}" settings delete global settings_enable_monitor_phantom_procs >/dev/null 2>&1 || true
    "${sh[@]}" device_config delete activity_manager max_phantom_processes >/dev/null 2>&1 || true
    "${sh[@]}" device_config delete activity_manager max_cached_processes >/dev/null 2>&1 || true
    "${sh[@]}" device_config delete activity_manager_native_boot use_freezer >/dev/null 2>&1 || true
    load_target_packages "$serial"
    for pkg in "${TARGET_PACKAGES[@]}"; do
        [[ -n "$pkg" ]] || continue
        "${sh[@]}" cmd appops set "$pkg" RUN_ANY_IN_BACKGROUND allow || true
        "${sh[@]}" cmd appops set "$pkg" RUN_IN_BACKGROUND allow || true
        "${sh[@]}" am set-bg-restriction-level --user 0 "$pkg" unrestricted || true
        "${sh[@]}" am set-standby-bucket "$pkg" active || true
    done
}

watchdog_running() {
    [[ -f "$WATCHDOG_PID" ]] || return 1
    local pid
    pid="$(cat "$WATCHDOG_PID" 2>/dev/null || true)"
    [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null
}

start_coloros_watchdog() {
    local serial="$1"
    if watchdog_running; then
        return 0
    fi
    if [[ "${ATENA_COLOROS_WATCHDOG:-1}" == "0" ]]; then
        return 0
    fi
    mkdir -p "$STATE_DIR"
    nohup bash "$SCRIPT_PATH" __coloros-watchdog "$serial" >>"$WATCHDOG_LOG" 2>&1 &
    printf '%s\n' "$!" >"$WATCHDOG_PID"
    disown || true
}

stop_coloros_watchdog() {
    if watchdog_running; then
        kill "$(cat "$WATCHDOG_PID")" 2>/dev/null || true
    fi
    rm -f "$WATCHDOG_PID"
}

apply_coloros_after_boot() {
    local serial
    serial="$(emulator_serial || true)"
    [[ -n "$serial" ]] || return 0
    if coloros_enabled; then
        apply_coloros_all "$serial"
        start_coloros_watchdog "$serial"
        printf 'perfil ColorOS (pior caso) reaplicado\n'
    fi
}

cmd_setup() {
    ensure_setup
}

cmd_start() {
    [[ -d "$SDK" ]] || die "Android SDK não encontrado em $SDK (defina ANDROID_HOME)"
    ensure_setup

    local serial
    serial="$(emulator_serial || true)"
    if [[ -n "$serial" ]] || avd_process_running; then
        printf 'emulador já está rodando%s\n' "${serial:+ em $serial}"
        wait_boot
        apply_coloros_after_boot
        return 0
    fi

    if [[ ! -r /dev/kvm || ! -w /dev/kvm ]]; then
        printf 'aviso: /dev/kvm indisponível; o emulador fica lento sem aceleração\n' >&2
    fi

    mkdir -p "$STATE_DIR"
    local -a args=(-avd "$AVD_NAME" -no-boot-anim)
    if [[ "${ATENA_EMULATOR_HEADLESS:-0}" == "1" ]]; then
        args+=(-no-window)
    fi

    printf 'subindo %s (log em %s)...\n' "$AVD_NAME" "$LOG_FILE"
    nohup "$EMULATOR" "${args[@]}" >"$LOG_FILE" 2>&1 &
    disown || true
    wait_boot
    apply_coloros_after_boot
}

cmd_stop() {
    require_sdk
    stop_coloros_watchdog
    local serial elapsed=0
    serial="$(emulator_serial || true)"
    if [[ -z "$serial" ]] && ! avd_process_running; then
        printf 'nenhum emulador rodando\n'
        return 0
    fi
    if [[ -n "$serial" ]]; then
        "$ADB" -s "$serial" emu kill >/dev/null 2>&1 || true
    fi
    while [[ "$elapsed" -lt 40 ]]; do
        serial="$(emulator_serial || true)"
        if [[ -z "$serial" ]] && ! avd_process_running; then
            printf 'emulador desligado\n'
            return 0
        fi
        sleep 1
        elapsed=$((elapsed + 1))
    done
    die "o emulador não desligou em 40s"
}

cmd_status() {
    require_sdk
    if [[ -f "$AVD_DIR/${AVD_NAME}.avd/config.ini" ]]; then
        printf 'AVD %s: criado\n' "$AVD_NAME"
    else
        printf 'AVD %s: ausente (rode setup)\n' "$AVD_NAME"
    fi
    if coloros_enabled; then
        printf 'perfil coloros: ativo\n'
    else
        printf 'perfil coloros: desligado\n'
    fi
    "$ADB" devices -l
}

cmd_install() {
    require_sdk
    local serial
    serial="$(emulator_serial || true)"
    [[ -n "$serial" ]] || die "nenhum emulador rodando (rode: ./scripts/android-emulator.sh start)"
    wait_boot

    [[ "$#" -gt 0 ]] || die "passe os APKs a instalar (ex.: $APK_DIR/atena-notes-release.apk)"
    local apk
    for apk in "$@"; do
        [[ -f "$apk" ]] || die "APK não encontrado: $apk"
        printf 'instalando %s...\n' "$(basename "$apk")"
        "$ADB" -s "$serial" install -r "$apk" || die "falha ao instalar $apk"
    done
    apply_coloros_after_boot
}

cmd_coloros() {
    local action="${1:-status}"
    require_sdk
    case "$action" in
        on)
            local serial
            serial="$(emulator_serial || true)"
            [[ -n "$serial" ]] || die "nenhum emulador rodando (rode start antes de coloros on)"
            wait_boot
            mkdir -p "$STATE_DIR"
            touch "$COLOROS_MARKER"
            apply_coloros_all "$serial"
            start_coloros_watchdog "$serial"
            printf 'perfil ColorOS (pior caso) ativo em %s\n' "$serial"
            ;;
        off)
            stop_coloros_watchdog
            rm -f "$COLOROS_MARKER"
            local serial
            serial="$(emulator_serial || true)"
            if [[ -n "$serial" ]]; then
                revert_coloros_all "$serial"
            fi
            printf 'perfil ColorOS desativado\n'
            ;;
        status)
            if coloros_enabled; then
                printf 'perfil coloros: ativo\n' 
            else
                printf 'perfil coloros: desligado\n'
            fi
            if watchdog_running; then
                printf 'watchdog de tela: rodando (pid %s)\n' "$(cat "$WATCHDOG_PID")"
            else
                printf 'watchdog de tela: parado\n'
            fi
            local serial
            serial="$(emulator_serial || true)"
            [[ -n "$serial" ]] || return 0
            local sh=("$ADB" -s "$serial" shell) pkg
            printf 'always_finish_activities=%s\n' "$("${sh[@]}" settings get global always_finish_activities 2>/dev/null | tr -d '\r' || true)"
            printf 'phantom e cache: %s / %s\n' \
                "$("${sh[@]}" dumpsys activity settings 2>/dev/null | grep -m1 -E 'max_phantom_processes=' | tr -d '\r' | xargs || true)" \
                "$("${sh[@]}" dumpsys activity settings 2>/dev/null | grep -m1 -E 'CUR_MAX_CACHED_PROCESSES=' | tr -d '\r' | xargs || true)"
            printf 'freezer: %s\n' "$("${sh[@]}" dumpsys activity 2>/dev/null | grep -m1 -E 'use_freezer=' | tr -d '\r' | xargs || true)"
            load_target_packages "$serial"
            for pkg in "${TARGET_PACKAGES[@]}"; do
                [[ -n "$pkg" ]] || continue
                printf '%s: bucket=%s restricao=%s appops=%s\n' "$pkg" \
                    "$("${sh[@]}" am get-standby-bucket "$pkg" 2>/dev/null | tr -d '\r' || true)" \
                    "$("${sh[@]}" am get-bg-restriction-level --user 0 "$pkg" 2>/dev/null | tr -d '\r' || true)" \
                    "$("${sh[@]}" cmd appops get "$pkg" RUN_ANY_IN_BACKGROUND 2>/dev/null | tr -d '\r' | xargs || true)"
            done
            ;;
        *)
            die "uso: coloros on|off|status"
            ;;
    esac
}

# Watchdog do perfil ColorOS: com a tela apagada, force-stop nos apps do
# monorepo (emula a ROM matando serviço em segundo plano) e sai quando o
# emulador some ou o perfil é desligado.
cmd_coloros_watchdog() {
    local serial="${1:-}"
    [[ -n "$serial" ]] || exit 1
    local fail=0 wake pkg pid
    while true; do
        coloros_enabled || exit 0
        wake="$("$ADB" -s "$serial" shell dumpsys power 2>/dev/null | grep -m1 'mWakefulness=' | cut -d= -f2 | tr -d '\r' || true)"
        if [[ -z "$wake" ]]; then
            fail=$((fail + 1))
            if [[ "$fail" -ge 6 ]]; then
                exit 0
            fi
            sleep 5
            continue
        fi
        fail=0
        if [[ "$wake" == "Asleep" || "$wake" == "Dozing" ]]; then
            load_target_packages "$serial"
            for pkg in "${TARGET_PACKAGES[@]}"; do
                [[ -n "$pkg" ]] || continue
                pid="$("$ADB" -s "$serial" shell pidof "$pkg" 2>/dev/null | tr -d '\r' || true)"
                if [[ -n "$pid" ]]; then
                    "$ADB" -s "$serial" shell am force-stop "$pkg" >/dev/null 2>&1 || true
                    printf '%s screen-off: force-stop %s\n' "$(date '+%H:%M:%S')" "$pkg"
                fi
            done
        fi
        sleep 5
    done
}

cmd_uninstall() {
    require_sdk
    stop_coloros_watchdog
    rm -f "$COLOROS_MARKER"
    cmd_stop
    if [[ -d "$AVD_DIR/${AVD_NAME}.avd" ]]; then
        "$AVDMANAGER" delete avd -n "$AVD_NAME" >/dev/null || die "falha ao remover o AVD $AVD_NAME"
        printf 'AVD %s removido (dados de teste apagados)\n' "$AVD_NAME"
    fi
    if [[ -x "$EMULATOR" ]]; then
        "$SDKMANAGER" --uninstall "emulator" >/dev/null || die "falha ao remover o emulador"
        printf 'pacote emulator removido\n'
    fi
    if [[ -d "$IMAGE_DIR" ]]; then
        "$SDKMANAGER" --uninstall "$SYSTEM_IMAGE" >/dev/null || die "falha ao remover a imagem"
        printf 'imagem %s removida\n' "$SYSTEM_IMAGE"
    fi
}

usage() {
    cat <<'EOF'
Emulador Android para testar os apps do monorepo.

  ./scripts/android-emulator.sh setup              instala emulador + imagem e cria o AVD
  ./scripts/android-emulator.sh start              sobe o emulador e espera o boot
  ./scripts/android-emulator.sh stop               desliga o emulador
  ./scripts/android-emulator.sh status             mostra AVD e aparelhos conectados
  ./scripts/android-emulator.sh install <apk...>   instala um ou mais APKs no emulador
  ./scripts/android-emulator.sh coloros on         ativa o perfil pior caso (tipo ColorOS)
  ./scripts/android-emulator.sh coloros off        desfaz o perfil e volta ao Android padrão
  ./scripts/android-emulator.sh coloros status     mostra o estado do perfil
  ./scripts/android-emulator.sh uninstall          remove o AVD e os pacotes do emulador

Requisitos: Android SDK em $ANDROID_HOME (ou ~/Android/Sdk), KVM e
cmdline-tools. O AVD usa API 36 (google_apis, x86_64), compatível com os
apps do monorepo (targetSdk 35/36).

O perfil "coloros" aproxima o emulador do pior caso de ROMs agressivas
(ColorOS/OxygenOS): apps sem stand-by, sem execução em background, Doze
rápido, freezer, teto de 1 processo em cache/phantom e force-stop quando a
tela apaga (watchdog no host). Fica gravado em
~/.local/state/atena/coloros-worst-case.enabled e é reaplicado no start e no
install até rodar "coloros off".

Variáveis opcionais:
  ATENA_AVD                    nome do AVD (padrão: Atena_API_36)
  ATENA_EMULATOR_HEADLESS=1    sobe sem janela
  ATENA_APK_OUT                pasta de APKs usada no exemplo do install
  ATENA_COLOROS_WATCHDOG=0     sobe o perfil ColorOS sem o watchdog de tela
EOF
}

main() {
    local cmd="${1:-}"
    shift || true
    case "$cmd" in
        setup) cmd_setup ;;
        start) cmd_start ;;
        stop) cmd_stop ;;
        status) cmd_status ;;
        install) cmd_install "$@" ;;
        coloros) cmd_coloros "$@" ;;
        __coloros-watchdog) cmd_coloros_watchdog "$@" ;;
        uninstall) cmd_uninstall ;;
        ""|-h|--help|help) usage ;;
        *) usage >&2; die "comando desconhecido: $cmd" ;;
    esac
}

main "$@"
