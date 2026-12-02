#!/usr/bin/env bash
# vk-workspace-mcp: install and manage the local VK Teams MCP server in Docker.
#
#   ./vkmcp.sh start <email> [--host <on-premise host>]   build, start, e-mail a one-time code
#   ./vkmcp.sh code <CODE>                                 confirm the code from the e-mail
#   ./vkmcp.sh resend                                      e-mail a new code (the old one stops working)
#   ./vkmcp.sh connect [claude|cursor|print]               register the MCP server in a client
#   ./vkmcp.sh check                                       call the MCP server: list chats
#   ./vkmcp.sh call <tool> '<json args>'                  call one MCP tool, print the JSON-RPC response
#   ./vkmcp.sh status | logs | stop | uninstall [--purge]
#
# Lines starting with "RESULT:" are meant for AI agents driving the install (see START_HERE.md).
# Works with bash 3.2 (macOS) and Linux; needs docker (with compose) and curl.

set -euo pipefail
cd "$(dirname "$0")"
ROOT=$(pwd)
ENV_FILE="$ROOT/.env"
CODE_MARK="$ROOT/.code-requested-at"   # epoch of the last code e-mail
BUILD_LOG="$ROOT/.vkmcp-build.log"
RESEND_GUARD_SECONDS=600
CONTAINER=vk-teams-mcp
VOLUME=vkteams-session

say() { printf '%s\n' "$*"; }
result() { printf 'RESULT: %s\n' "$*"; }
fail() { local r=$1; shift; result "$r"; say "$*" >&2; exit 1; }

env_get() {
    if [ -f "$ENV_FILE" ]; then sed -n "s/^$1=//p" "$ENV_FILE" | tr -d '\r' | tail -n 1; fi
}

env_set() {
    local tmp="$ENV_FILE.tmp"
    { grep -v "^$1=" "$ENV_FILE" || true; } > "$tmp"
    printf '%s=%s\n' "$1" "$2" >> "$tmp"
    mv "$tmp" "$ENV_FILE"
}

PORT=${VKTEAMS_PORT:-$(env_get VKTEAMS_PORT)}
PORT=${PORT:-8765}
BASE="http://127.0.0.1:$PORT"

# curl with the optional access token; prints the body, then the HTTP status on the last line.
http() {
    local token
    token=$(env_get VKTEAMS_ACCESS_TOKEN)
    if [ -n "$token" ]; then
        curl -sS -m 90 -w '\n%{http_code}' -H "Authorization: Bearer $token" "$@" 2>/dev/null || printf '\n000'
    else
        curl -sS -m 90 -w '\n%{http_code}' "$@" 2>/dev/null || printf '\n000'
    fi
}
body_of() { printf '%s' "$1" | sed '$d'; }
code_of() { printf '%s' "$1" | tail -n 1; }
# Tolerant of whitespace around ':' so it does not depend on how the server formats JSON.
json_field() { printf '%s' "$1" | sed -n "s/.*\"$2\"[[:space:]]*:[[:space:]]*\"\\([^\"]*\\)\".*/\\1/p" | head -n 1; }
# has <json> <field> <raw value>: e.g. has "$body" authorized true, has "$body" status '"authorized"'
has() { printf '%s' "$1" | grep -Eq "\"$2\"[[:space:]]*:[[:space:]]*$3"; }

compose() {
    if docker compose version >/dev/null 2>&1; then
        docker compose "$@"
    elif command -v docker-compose >/dev/null 2>&1; then
        docker-compose "$@"
    else
        fail NO_COMPOSE "Docker Compose is missing. Install Docker Desktop, or the docker-compose-plugin package on Linux."
    fi
}

ensure_tools() {
    command -v curl >/dev/null 2>&1 || fail NO_CURL "curl is required (macOS has it; Linux: apt install curl / dnf install curl)."
    command -v docker >/dev/null 2>&1 ||
        fail NO_DOCKER "Docker is not installed. Install Docker Desktop (macOS/Windows) or Docker Engine (Linux): https://docs.docker.com/get-docker/"
    local err
    err=$(docker info 2>&1 >/dev/null) && return 0
    if printf '%s' "$err" | grep -qi 'permission denied'; then
        fail DOCKER_PERMISSION "No access to the Docker socket. Linux: sudo usermod -aG docker \$USER, log out and in again, then retry."
    fi
    if [ "$(uname -s)" = Darwin ] && [ -d /Applications/Docker.app ]; then
        say "Docker is not running: starting Docker Desktop..."
        open -a Docker
        for _ in $(seq 1 60); do
            if docker info >/dev/null 2>&1; then return 0; fi
            sleep 3
        done
    fi
    fail DOCKER_NOT_RUNNING "Docker is installed but not running. Start Docker Desktop (Linux: sudo systemctl start docker) and retry."
}

status_body() { body_of "$(http "$BASE/auth/status")"; }

wait_until_up() {
    for _ in $(seq 1 60); do
        if status_body | grep -q '"authorized"'; then return 0; fi
        sleep 2
    done
    return 1
}

lower() { printf '%s' "$1" | tr '[:upper:]' '[:lower:]'; }

# ------------------------------------------------------------------------------------------ commands

cmd_start() {
    local email=${1:-} host=""
    shift || true
    while [ $# -gt 0 ]; do
        case $1 in
            --host) host=${2:-}; shift 2 || fail BAD_INPUT "--host needs a value" ;;
            *) fail BAD_INPUT "Unknown option: $1" ;;
        esac
    done
    printf '%s' "$email" | grep -Eq '^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}$' ||
        fail BAD_EMAIL "Usage: ./vkmcp.sh start <email you sign in to VK Teams with> [--host <on-premise host>]"
    if [ -n "$host" ]; then
        printf '%s' "$host" | grep -Eq '^[A-Za-z0-9.-]+$' || fail BAD_INPUT "--host must be a bare host name, e.g. myteam.company.ru"
    fi

    ensure_tools

    [ -f "$ENV_FILE" ] || cp "$ROOT/.env.example" "$ENV_FILE"
    env_set VKTEAMS_EMAIL "$email"
    env_set VKTEAMS_PORT "$PORT"
    if [ -n "$host" ]; then
        env_set VKTEAMS_HOST "$host"
        env_set VKTEAMS_API_HOST ""
        env_set VKTEAMS_API_VERSION ""
    fi
    chmod 600 "$ENV_FILE"

    say "Building and starting the container on 127.0.0.1:$PORT (the first build takes 3-6 minutes)..."
    if ! compose up -d --build > "$BUILD_LOG" 2>&1; then
        tail -n 25 "$BUILD_LOG" >&2
        if grep -qiE 'port is already allocated|address already in use|ports are not available' "$BUILD_LOG"; then
            fail PORT_BUSY "Port $PORT is taken. Retry on another port: VKTEAMS_PORT=8766 ./vkmcp.sh start $email"
        fi
        fail START_FAILED "docker compose up failed; full log: $BUILD_LOG"
    fi
    wait_until_up || fail NOT_RESPONDING "The container started but does not answer on $BASE. See: ./vkmcp.sh logs"

    local status user
    status=$(status_body)
    user=$(json_field "$status" user)
    if has "$status" authorized true && [ "$(lower "$user")" = "$(lower "$email")" ]; then
        result ALREADY_AUTHORIZED
        say "Already signed in as $user (session kept in the Docker volume $VOLUME). Next: ./vkmcp.sh connect"
        return 0
    fi
    request_code normal "$email"
}

request_code() {
    local mode=$1 email=$2 now last
    now=$(date +%s)
    if [ "$mode" != force ] && [ -f "$CODE_MARK" ]; then
        last=$(cat "$CODE_MARK" 2>/dev/null || echo 0)
        if [ $((now - last)) -lt $RESEND_GUARD_SECONDS ]; then
            result CODE_ALREADY_SENT
            say "A code was e-mailed to $email $(( (now - last) / 60 )) min ago and is still the valid one."
            say "Ask the user for it. Use ./vkmcp.sh resend only if that e-mail never arrived."
            return 0
        fi
    fi
    local resp
    resp=$(http -X POST "$BASE/auth/request-code")
    if [ "$(code_of "$resp")" = 200 ] && body_of "$resp" | grep -q '"code_sent"'; then
        printf '%s' "$now" > "$CODE_MARK"
        result CODE_SENT
        say "VK Teams e-mailed a one-time code to $email. Ask the user to paste it here, then run: ./vkmcp.sh code <CODE>"
        return 0
    fi
    fail CODE_REQUEST_FAILED "VK Teams did not send a code: $(body_of "$resp" | head -c 400)"
}

cmd_resend() {
    ensure_tools
    wait_until_up || fail NOT_RUNNING "The server is not running. Run ./vkmcp.sh start <email> first."
    request_code force "$(env_get VKTEAMS_EMAIL)"
}

cmd_code() {
    local code resp body
    code=$(printf '%s' "${1:-}" | tr -cd 'A-Za-z0-9' | tr '[:lower:]' '[:upper:]')
    [ -n "$code" ] || fail BAD_INPUT "Usage: ./vkmcp.sh code <CODE from the e-mail>"
    command -v curl >/dev/null 2>&1 || fail NO_CURL "curl is required."
    wait_until_up || fail NOT_RUNNING "The server is not running. Run ./vkmcp.sh start <email> first."
    resp=$(http -X POST -H 'Content-Type: application/json' -d "{\"code\":\"$code\"}" "$BASE/auth/confirm-code")
    body=$(body_of "$resp")
    if [ "$(code_of "$resp")" = 200 ] && has "$body" status '"authorized"'; then
        rm -f "$CODE_MARK"
        result AUTHORIZED
        say "Signed in as $(json_field "$body" user). Next: ./vkmcp.sh connect"
        return 0
    fi
    result CODE_REJECTED
    say "VK Teams did not accept the code: $(json_field "$body" message)" >&2
    say "No new e-mail was sent. Ask the user to re-check the LATEST e-mail from VK Teams and retry ./vkmcp.sh code <CODE>." >&2
    exit 1
}

cmd_status() {
    command -v docker >/dev/null 2>&1 && docker ps -a --filter "name=^${CONTAINER}$" --format 'container: {{.Status}}' 2>/dev/null || true
    local s
    s=$(status_body)
    if has "$s" authorized true; then
        result AUTHORIZED
    elif has "$s" expired true; then
        result SESSION_EXPIRED
    elif printf '%s' "$s" | grep -q '"authorized"'; then
        result NOT_AUTHORIZED
    else
        result NOT_RUNNING
    fi
    [ -n "$s" ] && say "$s"
    return 0
}

cmd_connect() {
    local client=${1:-auto} url="$BASE/mcp" token
    token=$(env_get VKTEAMS_ACCESS_TOKEN)
    if [ "$client" = auto ]; then
        if command -v claude >/dev/null 2>&1; then client=claude; else client=print; fi
    fi
    case $client in
        claude)
            command -v claude >/dev/null 2>&1 || fail NO_CLIENT "The claude CLI is not on PATH."
            if claude mcp list 2>/dev/null | grep -q '^vk-teams:'; then
                claude mcp remove vk-teams --scope user >/dev/null 2>&1 || true
            fi
            if [ -n "$token" ]; then
                claude mcp add --transport http --scope user vk-teams "$url" --header "Authorization: Bearer $token" >/dev/null
            else
                claude mcp add --transport http --scope user vk-teams "$url" >/dev/null
            fi
            result CONNECTED_CLAUDE
            say "Added MCP server vk-teams -> $url to Claude Code (user scope). It appears in new Claude Code sessions."
            ;;
        cursor)
            command -v python3 >/dev/null 2>&1 || { cmd_connect print; return; }
            mkdir -p "$HOME/.cursor"
            python3 -I - "$HOME/.cursor/mcp.json" "$url" "$token" <<'PY'
import json, os, sys
path, url, token = sys.argv[1], sys.argv[2], sys.argv[3]
cfg = {}
if os.path.exists(path):
    with open(path) as f:
        text = f.read().strip()
    cfg = json.loads(text) if text else {}
entry = {"url": url}
if token:
    entry["headers"] = {"Authorization": "Bearer " + token}
cfg.setdefault("mcpServers", {})["vk-teams"] = entry
with open(path, "w") as f:
    json.dump(cfg, f, indent=2, ensure_ascii=False)
    f.write("\n")
PY
            result CONNECTED_CURSOR
            say "Added vk-teams to ~/.cursor/mcp.json (other servers kept). Restart Cursor or reload MCP servers."
            ;;
        print)
            local headers=""
            [ -n "$token" ] && headers=", \"headers\": {\"Authorization\": \"Bearer $token\"}"
            result MANUAL_CONNECT
            say "Streamable HTTP MCP endpoint: $url"
            say "JSON config (Cursor, Windsurf, Claude Desktop via mcp-remote and most clients):"
            say "  {\"mcpServers\": {\"vk-teams\": {\"url\": \"$url\"$headers}}}"
            say "stdio-only clients: {\"command\": \"npx\", \"args\": [\"-y\", \"mcp-remote\", \"$url\"]}"
            ;;
        *) fail BAD_INPUT "Usage: ./vkmcp.sh connect [claude|cursor|print]" ;;
    esac
}

# A real MCP round trip over Streamable HTTP: initialize, then tools/call get_chats.
cmd_check() {
    local token hdrs sid resp chats
    token=$(env_get VKTEAMS_ACCESS_TOKEN)
    hdrs=(-H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream')
    [ -n "$token" ] && hdrs+=(-H "Authorization: Bearer $token")
    sid=$(curl -sS -m 30 -D - -o /dev/null "${hdrs[@]}" -X POST "$BASE/mcp" \
        -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"vkmcp-check","version":"1"}}}' \
        2>/dev/null | tr -d '\r' | sed -n 's/^[Mm]cp-[Ss]ession-[Ii]d: //p')
    [ -n "$sid" ] || fail CHECK_FAILED "The MCP endpoint $BASE/mcp did not answer initialize. Is the server running? ./vkmcp.sh status"
    curl -sS -m 30 -o /dev/null "${hdrs[@]}" -H "Mcp-Session-Id: $sid" -X POST "$BASE/mcp" \
        -d '{"jsonrpc":"2.0","method":"notifications/initialized"}' 2>/dev/null || true
    resp=$(curl -sS -m 180 "${hdrs[@]}" -H "Mcp-Session-Id: $sid" -X POST "$BASE/mcp" \
        -d '{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"get_chats","arguments":{}}}' 2>/dev/null || true)
    if has "$resp" isError true; then
        fail CHECK_FAILED "get_chats failed: $(printf '%s' "$resp" | sed -n 's/.*"text":"\([^"]*\)".*/\1/p' | head -c 300)"
    fi
    chats=$(printf '%s' "$resp" | grep -o 'chatId' | wc -l | tr -d ' ')
    [ "$chats" -gt 0 ] || fail CHECK_FAILED "get_chats returned no chats: $(printf '%s' "$resp" | head -c 300)"
    result OK
    say "MCP works: get_chats returned $chats chats."
}

# Calls one MCP tool and prints the JSON-RPC response (its result.content[0].text holds the tool's JSON).
# For scripts and agents whose client has no vk-teams tools loaded, e.g.:
#   ./vkmcp.sh call get_messages '{"from":"2026-11-27","to":"2026-11-27T23:59:59","limit":200}'
cmd_call() {
    local tool=${1:-} args=${2:-} token hdrs sid
    printf '%s' "$tool" | grep -Eq '^[a-z_]+$' || fail BAD_INPUT "Usage: ./vkmcp.sh call <tool> '<json arguments>'"
    [ -n "$args" ] || args='{}'
    token=$(env_get VKTEAMS_ACCESS_TOKEN)
    hdrs=(-H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream')
    [ -n "$token" ] && hdrs+=(-H "Authorization: Bearer $token")
    sid=$(curl -sS -m 30 -D - -o /dev/null "${hdrs[@]}" -X POST "$BASE/mcp" \
        -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"vkmcp-call","version":"1"}}}' \
        2>/dev/null | tr -d '\r' | sed -n 's/^[Mm]cp-[Ss]ession-[Ii]d: //p')
    [ -n "$sid" ] || fail NOT_RUNNING "The MCP endpoint $BASE/mcp does not answer. Check: ./vkmcp.sh status"
    curl -sS -m 30 -o /dev/null "${hdrs[@]}" -H "Mcp-Session-Id: $sid" -X POST "$BASE/mcp" \
        -d '{"jsonrpc":"2.0","method":"notifications/initialized"}' 2>/dev/null || true
    curl -sS -m 600 "${hdrs[@]}" -H "Mcp-Session-Id: $sid" -X POST "$BASE/mcp" \
        -d "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"$tool\",\"arguments\":$args}}" |
        sed -n 's/^data://p'
}

cmd_logs() { compose logs --tail 100; }

cmd_stop() {
    ensure_tools
    compose down
    result STOPPED
    say "Container removed; the session stays in the Docker volume $VOLUME. Start again: docker compose up -d"
}

cmd_uninstall() {
    ensure_tools
    compose down --rmi local || true
    if [ "${1:-}" = --purge ]; then
        docker volume rm "$VOLUME" >/dev/null 2>&1 || true
        rm -f "$ENV_FILE" "$CODE_MARK" "$BUILD_LOG"
        say "Removed the session volume $VOLUME and .env."
    fi
    if command -v claude >/dev/null 2>&1; then claude mcp remove vk-teams --scope user >/dev/null 2>&1 || true; fi
    result UNINSTALLED
}

case ${1:-help} in
    start) shift; cmd_start "$@" ;;
    code) shift; cmd_code "${1:-}" ;;
    resend) cmd_resend ;;
    connect) shift; cmd_connect "${1:-auto}" ;;
    check) cmd_check ;;
    call) shift; cmd_call "${1:-}" "${2:-}" ;;
    status) cmd_status ;;
    logs) cmd_logs ;;
    stop) cmd_stop ;;
    uninstall) shift; cmd_uninstall "${1:-}" ;;
    *) sed -n '2,13p' "$0" | sed 's/^# \{0,1\}//' ;;
esac
