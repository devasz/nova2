#!/usr/bin/env bash
# e2e/scenarios/reconnect.sh — agent survives force-stop and comes back online.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
NOVA2_API="${NOVA2_API:-http://127.0.0.1:8080}"
NOVA2_OPERATOR_TOKEN="${NOVA2_OPERATOR_TOKEN:-dev-operator-token}"

PKG="id.nova2.agent"
log() { printf '[reconnect] %s\n' "$*"; }

command -v adb >/dev/null || { log "SKIP: adb not available"; exit 0; }
if [[ -z "${ANDROID_SERIAL:-}" ]]; then
  ANDROID_SERIAL=$(adb devices | awk 'NR>1 && $2=="device" {print $1; exit}')
fi
[[ -n "$ANDROID_SERIAL" ]] || { log "SKIP: no device connected"; exit 0; }
if ! curl -sf -H "Authorization: Bearer $NOVA2_OPERATOR_TOKEN" "$NOVA2_API/api/v1/devices" >/dev/null; then
  log "SKIP: gateway not reachable at $NOVA2_API"; exit 0
fi
A=(adb -s "$ANDROID_SERIAL")
api() { curl -s -H "Authorization: Bearer $NOVA2_OPERATOR_TOKEN" "$@"; }

is_online() {
  api "$NOVA2_API/api/v1/devices" | jq -e --arg d "$ANDROID_SERIAL" \
    '.[] | select(.deviceId==$d and .online==true)' >/dev/null 2>&1
}

wait_offline() {
  for _ in $(seq 1 45); do
    is_online || { log "device offline at gateway"; return 0; }
    sleep 2
  done
  log "ERROR: device still online after force-stop"; return 1
}
wait_online() {
  for _ in $(seq 1 60); do
    is_online && { log "device online at gateway"; return 0; }
    sleep 2
  done
  log "ERROR: device did not come back online"; return 1
}

log "force-stopping $PKG"
"${A[@]}" shell am force-stop "$PKG"
wait_offline

log "relaunching $PKG"
"${A[@]}" shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null
wait_online

log "PASS: reconnect scenario"
