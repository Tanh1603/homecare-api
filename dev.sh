#!/usr/bin/env bash
# HomeCare API local development runner (Linux, WSL, macOS, and Windows Git Bash).
set -euo pipefail

ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
cd "$ROOT"
LOG_DIR="$ROOT/build/dev-logs"
SERVICES=(provider household booking commerce review notification media gateway)
declare -A HTTP=( [provider]=8083 [household]=8082 [booking]=8084 [commerce]=8085 [review]=8086 [notification]=8087 [media]=8088 [gateway]=8080 )
declare -A GRPC=( [provider]=9083 [household]=9082 [booking]=9084 [commerce]=9085 [media]=9088 )
declare -A DB=( [provider]=provider_db [household]=household_db [booking]=booking_db [commerce]=commerce_db [review]=review_db [notification]=notification_db [media]=media_db )

is_windows_bash() {
    case "$(uname -s 2>/dev/null || true)" in
        MINGW*|MSYS*|CYGWIN*) return 0 ;;
        *) return 1 ;;
    esac
}

to_native_path() {
    local p=$1
    if is_windows_bash && command -v cygpath >/dev/null 2>&1; then
        cygpath -w "$p"
    else
        printf '%s\n' "$p"
    fi
}

usage() {
    cat <<'USAGE'
HomeCare API - Local terminal dev runner
  ./dev.sh infra                         Start PostgreSQL, Redis, RabbitMQ
  ./dev.sh infra-stop                    Stop infrastructure (keep volumes)
  ./dev.sh booking                       Run one service in foreground (bootRun)
  ./dev.sh booking -Bg                   Build and run in background (bootJar)
  ./dev.sh provider household booking gateway
  ./dev.sh all                           Build once, start all 8 services
  ./dev.sh all -NewWindow                Background services + separate log terminals
  ./dev.sh all -NoBuild                  Reuse existing bootJar files
  ./dev.sh status                        Show service ports and tracked PID status
  ./dev.sh logs booking -f               Follow stdout and stderr logs
  ./dev.sh logs booking -Lines 100       Show last 100 lines per log
  ./dev.sh stop booking                  Stop tracked service
  ./dev.sh stop all                      Stop all tracked services

Options: -Bg / -Background / --background
         -NoBuild / --no-build (background or multi-service only)
         -NewWindow / --new-window
         -EnvFile PATH / --env-file PATH (overlay instead of .env.local)
         -Lines N / --lines N; -f / -Follow / --follow
Services: provider household booking commerce review notification media gateway
          Full names such as booking-service are also accepted.
USAGE
}
die() { printf 'Error: %s\n' "$*" >&2; exit 1; }
warn() { printf 'Warning: %s\n' "$*" >&2; }
resolve() {
    local name=${1,,}
    name=${name%-service}
    case "$name" in
        provider|household|booking|commerce|review|notification|media|gateway) printf '%s\n' "$name" ;;
        *) die "Unknown service: $1" ;;
    esac
}
trim() {
    local s=$1
    s=${s#"${s%%[![:space:]]*}"}
    s=${s%"${s##*[![:space:]]}"}
    printf '%s' "$s"
}
# Parse KEY=VALUE as data; do not source or evaluate dotenv files.
load_env_file() {
    local file=$1 line key value
    [[ -f "$file" ]] || return 0
    printf 'Loaded env: %s\n' "$file"
    while IFS= read -r line || [[ -n "$line" ]]; do
        line=${line#$'\xef\xbb\xbf'}
        line=${line//$'\r'/}
        line=$(trim "$line")
        [[ -z "$line" || "$line" == \#* || "$line" != *=* ]] && continue
        if [[ "$line" == 'export '* ]]; then line=$(trim "${line#export }"); fi
        key=$(trim "${line%%=*}")
        value=$(trim "${line#*=}")
        [[ "$key" =~ ^[a-zA-Z_][a-zA-Z0-9_]*$ ]] || continue
        if [[ ${#value} -ge 2 && ( ( "$value" == \"*\" ) || ( "$value" == \'*\' ) ) ]]; then
            value=${value:1:${#value}-2}
        fi
        export "$key=$value"
    done < "$file"
}
load_env() {
    local overlay=${env_file:-.env.local}
    [[ "$overlay" == /* ]] || overlay="$ROOT/$overlay"
    load_env_file "$ROOT/.env"
    load_env_file "$overlay"
    if [[ ! -f "$ROOT/.env" && ! -f "$overlay" ]]; then
        warn 'No env files found; using shell environment and application defaults.'
    fi
    export DB_HOST=${DB_HOST:-localhost} DB_PORT=${DB_PORT:-5432}
    if [[ -z ${DB_USER:-} && -n ${POSTGRES_USER:-} ]]; then export DB_USER=$POSTGRES_USER; fi
    if [[ -z ${DB_PASSWORD:-} && -n ${POSTGRES_PASSWORD:-} ]]; then export DB_PASSWORD=$POSTGRES_PASSWORD; fi
    unset SERVER_PORT JAVA_TOOL_OPTIONS
}
apply_service_env() {
    local svc=$1
    unset SERVER_PORT JAVA_TOOL_OPTIONS DB_URL
    if [[ -n ${DB[$svc]:-} ]]; then
        export DB_URL="jdbc:postgresql://${DB_HOST}:${DB_PORT}/${DB[$svc]}"
    fi
}
pid_file() { printf '%s/%s-service.pid' "$LOG_DIR" "$1"; }
# Linux process start time protects against killing an unrelated reused PID; falls back to kill -0 elsewhere.
process_start() {
    local pid=$1 stat
    local -a fields
    [[ "$pid" =~ ^[1-9][0-9]*$ ]] || return 1
    if [[ -r "/proc/$pid/stat" ]]; then
        if IFS= read -r stat < "/proc/$pid/stat"; then
            read -r -a fields <<< "${stat##*) }"
            if [[ ${fields[0]:-} == Z ]]; then return 1; fi
            if [[ -n ${fields[19]:-} ]]; then
                printf '%s\n' "${fields[19]}"
                return 0
            fi
        fi
    fi
    kill -0 "$pid" 2>/dev/null || return 1
    printf 'alive\n'
}
tracked_pid() {
    local file pid started actual
    file=$(pid_file "$1")
    [[ -f "$file" ]] || return 1
    read -r pid started < "$file" || return 1
    actual=$(process_start "$pid") || return 1
    [[ "$actual" == "$started" ]] || return 1
    printf '%s\n' "$pid"
}
port_listening() {
    local port=$1
    if command -v ss >/dev/null 2>&1; then
        [[ -n $(ss -H -ltn "sport = :$port" 2>/dev/null || true) ]]
    elif is_windows_bash && command -v netstat >/dev/null 2>&1; then
        netstat -ano 2>/dev/null | grep -E "(:|\.)${port}[[:space:]]+.*LISTENING" >/dev/null 2>&1
    else
        timeout 1 bash -c 'exec 3<>/dev/tcp/127.0.0.1/"$1"' _ "$port" 2>/dev/null
    fi
}
stop_windows_service() {
    local svc=$1 repo_name
    repo_name=$(basename "$ROOT")

    powershell.exe -NoProfile -Command "
        Get-CimInstance Win32_Process |
            Where-Object {
                \$_.Name -eq 'java.exe' -and
                \$_.CommandLine -match '${repo_name}.*${svc}-service.*\.jar'
            } |
            ForEach-Object {
                Write-Host \"Stopping ${svc}-service PID: \$(\$_.ProcessId)\"
                Stop-Process -Id \$_.ProcessId -Force -ErrorAction Stop
            }
    "
}

stop_service() {
    local svc=$1 pid i
    if is_windows_bash; then
    stop_windows_service "$svc"
    rm -f -- "$(pid_file "$svc")"
    return 0
    fi
    if pid=$(tracked_pid "$svc"); then
        printf 'Stopping %s-service (PID %s)...\n' "$svc" "$pid"
        kill -TERM "$pid" 2>/dev/null || true
        for ((i=0; i<50; i++)); do
            tracked_pid "$svc" >/dev/null || break
            sleep 0.2
        done
        if tracked_pid "$svc" >/dev/null; then
            warn "Forcing stop of $svc-service after 10 seconds"
            kill -KILL "$pid" 2>/dev/null || true
            for ((i=0; i<10; i++)); do
                tracked_pid "$svc" >/dev/null || break
                sleep 0.2
            done
        fi
        if tracked_pid "$svc" >/dev/null; then die "Could not stop $svc-service (PID $pid)"; fi
    fi
    rm -f -- "$(pid_file "$svc")"
}
show_status() {
    local svc pid status
    printf '%-22s %-7s %-7s %-8s %s\n' SERVICE HTTP gRPC PID STATUS
    for svc in "${SERVICES[@]}"; do
        pid=$(tracked_pid "$svc") || pid=-
        if port_listening "${HTTP[$svc]}"; then
            if [[ "$pid" != - ]]; then status=UP; else status='LISTENING (external)'; fi
        elif [[ "$pid" != - ]]; then status=STARTING
        else status=STOPPED
        fi
        printf '%-22s %-7s %-7s %-8s %s\n' "$svc-service" "${HTTP[$svc]}" "${GRPC[$svc]:--}" "$pid" "$status"
    done
}
find_jar() {
    local svc=$1 dir jar best
    for dir in "$ROOT/build/services/$svc-service/libs" "$ROOT/services/$svc-service/build/libs"; do
        best=''
        for jar in "$dir"/*.jar; do
            [[ -f "$jar" ]] || continue
            case "$jar" in *-plain.jar|*-sources.jar|*-javadoc.jar) continue ;; esac
            if [[ -z "$best" || "$jar" -nt "$best" ]]; then best=$jar; fi
        done
        if [[ -n "$best" ]]; then printf '%s\n' "$best"; return 0; fi
    done
    die "bootJar not found for $svc-service. Re-run without -NoBuild."
}
resolve_java() {
    if [[ -n ${JAVA_HOME:-} ]]; then
        if is_windows_bash && [[ -x "$JAVA_HOME/bin/java.exe" ]]; then
            printf '%s\n' "$JAVA_HOME/bin/java.exe"
            return 0
        fi
        if [[ -x "$JAVA_HOME/bin/java" ]]; then
            printf '%s\n' "$JAVA_HOME/bin/java"
            return 0
        fi
    fi
    command -v java || die 'Java not found in JAVA_HOME or PATH.'
}
open_log_window() {
    local svc=$1 out=$2 err=$3
    if [[ -n ${TMUX:-} ]] && command -v tmux >/dev/null 2>&1; then
        tmux new-window -d -n "$svc-service" tail -n "$lines" -F "$out" "$err" || warn "Could not open tmux window for $svc-service"
    elif [[ -n ${DISPLAY:-}${WAYLAND_DISPLAY:-} ]]; then
        if command -v gnome-terminal >/dev/null 2>&1; then
            gnome-terminal --window --title="$svc-service" -- tail -n "$lines" -F "$out" "$err" &
        elif command -v konsole >/dev/null 2>&1; then
            konsole --new-tab -p "tabtitle=$svc-service" -e tail -n "$lines" -F "$out" "$err" &
        elif command -v xterm >/dev/null 2>&1; then
            xterm -T "$svc-service" -e tail -n "$lines" -F "$out" "$err" &
        else warn "No supported terminal; use ./dev.sh logs $svc -f"; fi
    else
        warn "Headless session; use ./dev.sh logs $svc -f or run inside tmux."
    fi
}

background=false; no_build=false; new_window=false; follow=false; lines=80; env_file=''
targets=()
while (($#)); do
    case "$1" in
        -Bg|-Background|--background) background=true ;;
        -NoBuild|--no-build) no_build=true ;;
        -NewWindow|--new-window) new_window=true ;;
        -f|-Follow|--follow) follow=true ;;
        -Lines|--lines) (($# >= 2)) || die 'Missing -Lines value'; lines=$2; shift ;;
        -EnvFile|--env-file) (($# >= 2)) || die 'Missing -EnvFile path'; env_file=$2; shift ;;
        -h|--help|help|'/?') usage; exit 0 ;;
        -*) die "Unknown option: $1" ;;
        *) targets+=("$1") ;;
    esac
    shift
done
[[ "$lines" =~ ^[0-9]+$ ]] || die '-Lines must be a non-negative integer.'
if ((${#targets[@]} == 0)); then usage; exit 0; fi

select_services() {
    local name svc
    local -A requested=()
    for name in "$@"; do
        if [[ ${name,,} == all ]]; then
            for svc in "${SERVICES[@]}"; do requested[$svc]=1; done
        else
            svc=$(resolve "$name") || exit 1
            requested[$svc]=1
        fi
    done
    selected=()
    for svc in "${SERVICES[@]}"; do
        if [[ ${requested[$svc]:-0} == 1 ]]; then selected+=("$svc"); fi
    done
}
resolve_compose_env() {
    local f="${env_file:-.env.dev}"
    [[ -f "$f" ]] && printf '%s\n' "$f" || printf '\n'
}

resolve_network_name() {
    local f=$1 net="homecare-shared"
    if [[ -n "$f" && -f "$f" ]]; then
        local parsed
        parsed=$(grep -E '^[[:space:]]*HOMECARE_NETWORK_NAME=' "$f" | tail -n 1 | cut -d= -f2- | tr -d '"\r ')
        [[ -n "$parsed" ]] && net="$parsed"
    fi
    printf '%s\n' "${HOMECARE_NETWORK_NAME:-$net}"
}

ensure_network() {
    local net
    net=$(resolve_network_name "${1:-}")
    docker network inspect "$net" >/dev/null 2>&1 || docker network create "$net" >/dev/null
}

compose_cmd() {
    local f=$1; shift
    if [[ -n "$f" && -f "$f" ]]; then
        docker compose --env-file "$f" "$@"
    else
        docker compose "$@"
    fi
}

case "${targets[0],,}" in
    infra)
        local_env=$(resolve_compose_env)
        ensure_network "$local_env"
        compose_cmd "$local_env" -f compose.infra.yml up -d
        exit $?
        ;;
    app)
        local_env="${env_file:-.env.dev}"
        [[ -f "$local_env" ]] || die "Missing $local_env (copy from .env.dev.example or pass --env-file)"
        ensure_network "$local_env"
        exec docker compose --env-file "$local_env" -f compose.app.yml up -d
        ;;
    monitoring)
        local_env=$(resolve_compose_env)
        ensure_network "$local_env"
        compose_cmd "$local_env" -f compose.observability.yml --profile monitoring up -d
        exit $?
        ;;
    telemetry)
        local_env=$(resolve_compose_env)
        ensure_network "$local_env"
        compose_cmd "$local_env" -f compose.observability.yml --profile telemetry up -d
        exit $?
        ;;
    observability)
        local_env=$(resolve_compose_env)
        ensure_network "$local_env"
        compose_cmd "$local_env" -f compose.observability.yml --profile observability up -d
        exit $?
        ;;
    full)
        local_env="${env_file:-.env.dev}"
        [[ -f "$local_env" ]] || die "Missing $local_env (copy from .env.dev.example or pass --env-file)"
        ensure_network "$local_env"
        docker compose --env-file "$local_env" -f compose.infra.yml up -d
        docker compose --env-file "$local_env" -f compose.app.yml up -d
        exec docker compose --env-file "$local_env" -f compose.observability.yml --profile observability up -d
        ;;
    compose-status)
        local_env=$(resolve_compose_env)
        net=$(resolve_network_name "$local_env")
        exec docker ps --filter "network=$net" --format 'table {{.Names}}\t{{.Status}}\t{{.Ports}}'
        ;;
    compose-logs)
        local_env=$(resolve_compose_env)
        svc="${targets[1]:-}"
        [[ -n "$svc" ]] || die 'Usage: ./dev.sh compose-logs <service> [-f] [-n N]'
        if "$follow"; then
            compose_cmd "$local_env" -f compose.app.yml logs --tail "$lines" -f "$svc"
        else
            compose_cmd "$local_env" -f compose.app.yml logs --tail "$lines" "$svc"
        fi
        exit $?
        ;;
    compose-stop)
        local_env=$(resolve_compose_env)
        compose_cmd "$local_env" -f compose.observability.yml --profile observability stop || true
        [[ -n "$local_env" ]] && docker compose --env-file "$local_env" -f compose.app.yml stop || true
        compose_cmd "$local_env" -f compose.infra.yml stop || true
        exit 0
        ;;
    infra-stop)
        local_env=$(resolve_compose_env)
        compose_cmd "$local_env" -f compose.infra.yml stop
        exit $?
        ;;
    observability-stop)
        local_env=$(resolve_compose_env)
        compose_cmd "$local_env" -f compose.observability.yml --profile observability stop
        exit $?
        ;;
    status)
        show_status
        local_env=$(resolve_compose_env)
        net=$(resolve_network_name "$local_env")
        if command -v docker >/dev/null 2>&1; then
            echo "--- Docker Compose ($net) ---"
            docker ps --filter "network=$net" --format 'table {{.Names}}\t{{.Status}}\t{{.Ports}}' 2>/dev/null || true
        fi
        exit 0
        ;;
    logs)
        ((${#targets[@]} == 2)) || die 'Usage: ./dev.sh logs <service> [-f] [-Lines N]'
        svc=$(resolve "${targets[1]}") || exit 1
        files=()
        for file in "$LOG_DIR/$svc-service.log" "$LOG_DIR/$svc-service.err.log"; do
            if [[ -f "$file" ]]; then files+=("$file"); fi
        done
        ((${#files[@]})) || die "No log files for $svc-service"
        if "$follow"; then exec tail -n "$lines" -F "${files[@]}"; fi
        exec tail -n "$lines" "${files[@]}"
        ;;
    stop)
        if ((${#targets[@]} == 1)); then select_services all; else select_services "${targets[@]:1}"; fi
        for ((i=${#selected[@]}-1; i>=0; i--)); do stop_service "${selected[i]}"; done
        exit 0
        ;;
esac

select_services "${targets[@]}"
load_env
if ((${#selected[@]} == 1)) && ! "$background" && ! "$new_window"; then
    svc=${selected[0]}
    if "$no_build"; then warn '-NoBuild applies to background/multi-service only; use -Bg -NoBuild to reuse a JAR.'; fi
    apply_service_env "$svc"
    printf 'Starting %s-service in foreground (HTTP :%s)...\n' "$svc" "${HTTP[$svc]}"
    if is_windows_bash; then
        MSYS_NO_PATHCONV=1 exec cmd.exe //c gradlew.bat ":services:$svc-service:bootRun" --console=plain --max-workers=2 --no-parallel
    else
        exec bash ./gradlew ":services:$svc-service:bootRun" --console=plain --max-workers=2 --no-parallel
    fi
fi

mkdir -p "$LOG_DIR"
for svc in "${selected[@]}"; do stop_service "$svc"; done
if ! "$no_build"; then
    tasks=()

    for svc in "${selected[@]}"; do
        tasks+=(":services:$svc-service:bootJar")
    done

    printf 'Building JARs: %s\n' "${selected[*]}"

    bash ./gradlew "${tasks[@]}" \
        --max-workers=2 \
        --no-parallel
fi
java_exe=$(resolve_java) || exit 1
read -r -a jvm_args <<< "${DEV_JVM_OPTS:--XX:+UseSerialGC -Xms96m -Xmx256m -XX:MaxMetaspaceSize=128m}"
# Validate every artifact and port before launching any service.
declare -A jars=()
for svc in "${selected[@]}"; do
    jars[$svc]=$(find_jar "$svc") || exit 1
    if port_listening "${HTTP[$svc]}"; then die "HTTP port ${HTTP[$svc]} already in use ($svc-service)."; fi
    if [[ -n ${GRPC[$svc]:-} ]] && port_listening "${GRPC[$svc]}"; then die "gRPC port ${GRPC[$svc]} already in use ($svc-service)."; fi
done
for svc in "${selected[@]}"; do
    out="$LOG_DIR/$svc-service.log"; err="$LOG_DIR/$svc-service.err.log"
    jar_native=$(to_native_path "${jars[$svc]}")
    (
        trap '' HUP
        apply_service_env "$svc"
        exec "$java_exe" "${jvm_args[@]}" -jar "$jar_native"
    ) </dev/null >"$out" 2>"$err" &
    pid=$!
    if ! started=$(process_start "$pid"); then
        [[ -s "$err" ]] && tail -n 20 "$err" >&2 || true
        die "$svc-service exited early; see $err"
    fi
    printf '%s %s\n' "$pid" "$started" > "$(pid_file "$svc")"
    printf 'Started %-22s HTTP:%-5s PID:%s\n' "$svc-service" "${HTTP[$svc]}" "$pid"
    if "$new_window"; then open_log_window "$svc" "$out" "$err"; fi
done
printf '\nUse ./dev.sh status, ./dev.sh logs <service> -f, or ./dev.sh stop all.\n'
