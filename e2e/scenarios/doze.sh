#!/usr/bin/env bash
# e2e/scenarios/doze.sh — agent reconnects after a doze cycle.
# Only runs on an emulator (deviceidle force-idle is risky on real hardware)
# unless --force is passed.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
NOVA2_API="${NOVA2_API:-http://127.0.0.1:8080}"
NOVA2_OPERATOR_TOKEN="${NOVA2_OPERATOR_TOKEN:-dev-operator-token}"
VARIANT="release"
for arg in "$@"; do [[ "$arg" = "--debug" ]] && VARIANT="debug"; done
PKG="id.nova2.agent"
[[ "$VARIANT" = "debug" ]] && PKG="id.nova2.agent.debug"
FORCE=0
[[ "${1:-}" == "--force" ]] && FORCE=1

log() { printf '[doze] %s\n' "$*"; }

command -v adb >/dev/null || { log "SKIP: adb not available"; exit 0; }
if [[ -z "${ANDROID_SERIAL:-}" ]]; then
  ANDROID_SERIAL=$(adb devices | awk 'NR>1 && $2=="device" {print $1; exit}')
fi
[[ -n "$ANDROID_SERIAL" ]] || { log "SKIP: no device connected"; exit 0; }
if ! curl -sf -H "Authorization: Bearer $NOVA2_OPERATOR_TOKEN" "$NOVA2_API/api/v1/devices" >/dev/null; then
  log "SKIP: gateway not reachable at $NOVA2_API"; exit 0
fi
chars=$(adb -s "$ANDROID_SERIAL" shell getprop ro.build.characteristics | tr -d '\r')
if [[ $FORCE -eq 0 && "$chars" != *emulator* ]]; then
  log "SKIP: not an emulator (characteristics: $chars); use --force to override"
  exit 0
fi
A=(adb -s "$ANDROID_SERIAL")
api() { curl -s -H "Authorization: Bearer $NOVA2_OPERATOR_TOKEN" "$@"; }

is_online() {
  api "$NOVA2_API/api/v1/devices" | jq -e --arg d "$ANDROID_SERIAL" \
    '.[] | select(.online==true)' >/dev/null 2>&1
}
wait_online() {
  for _ in $(seq 1 90); do
    is_online && { log "device online"; return 0; }
    sleep 2
  done
  log "ERROR: device did not come back online within 180s"; return 1
}

log "forcing idle (doze)"
"${A[@]}" shell dumpsys deviceidle force-idle
sleep 15
log "exiting idle"
"${A[@]}" shell dumpsys deviceidle step || true
"${A[@]}" shell dumpsys deviceidle exit
wait_online
log "PASS: doze scenario"
