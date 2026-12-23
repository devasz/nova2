#!/usr/bin/env bash
# e2e/run.sh — end-to-end smoke test: build+install+provision the agent, then
# exercise the gateway HTTP API (device online, tap, screenshot, stream).
# Skips (SKIP, not FAIL) when no device or gateway is running.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
NOVA2_API="${NOVA2_API:-http://127.0.0.1:8080}"
NOVA2_OPERATOR_TOKEN="${NOVA2_OPERATOR_TOKEN:-dev-operator-token}"
export NOVA2_OPERATOR_TOKEN

log() { printf '[e2e] %s\n' "$*"; }
pass=0; fail=0; skip=0
step_pass() { printf '[e2e] PASS  %s\n' "$1"; pass=$((pass+1)); }
step_fail() { printf '[e2e] FAIL  %s\n' "$1"; fail=$((fail+1)); }
step_skip() { printf '[e2e] SKIP  %s\n' "$1"; skip=$((skip+1)); }

# Prerequisites — SKIP, not FAIL.
if ! command -v adb >/dev/null; then
  log "adb not available"; exit 3
fi
if [[ -z "${ANDROID_SERIAL:-}" ]]; then
  ANDROID_SERIAL=$(adb devices | awk 'NR>1 && $2=="device" {print $1; exit}')
fi
if [[ -z "$ANDROID_SERIAL" ]]; then
  step_skip "e2e suite (no device connected)"
  exit 0
fi
log "device: $ANDROID_SERIAL"
A=(adb -s "$ANDROID_SERIAL")

if ! curl -sf -H "Authorization: Bearer $NOVA2_OPERATOR_TOKEN" "$NOVA2_API/api/v1/devices" >/dev/null; then
  step_skip "e2e suite (gateway not reachable at $NOVA2_API)"
  exit 0
fi

api() { curl -s -H "Authorization: Bearer $NOVA2_OPERATOR_TOKEN" "$@"; }

# Step 1: build + install
if "$ROOT/deploy/push-agent.sh" --debug "$ANDROID_SERIAL"; then
  step_pass "build+install"
else
  step_fail "build+install"
fi

# Step 2: provision
if "$ROOT/deploy/provision.sh" --debug --server "ws://10.0.2.2:8080/gw" "$ANDROID_SERIAL"; then
  step_pass "provision"
else
  step_fail "provision"
fi

# Step 3: wait for device + approve pending enrollments (lab e2e auto-approve)
devid() { api "$NOVA2_API/api/v1/devices" | jq -r '[.[] | select(.online==true)][0].deviceId'; }
approve_pending() {
  api "$NOVA2_API/api/v1/enrollments?status=pending" | jq -r '.[].id' | while read -r id; do
    api -X POST "$NOVA2_API/api/v1/enrollments/$id/approve" >/dev/null
  done
}
approve_pending
online=0
for i in $(seq 1 60); do
  approve_pending
  if api "$NOVA2_API/api/v1/devices" | jq -e '.[] | select(.online==true)' >/dev/null 2>&1; then
    online=1; break
  fi
  sleep 2
done
[[ $online -eq 1 ]] && step_pass "device online at gateway" || step_fail "device online at gateway (timeout)"

# Step 4: send tap via API (input may be rejected if no capable driver; report)
if api -X POST -H 'Content-Type: application/json' \
    -d '{"kind":"tap","x":540,"y":1200,"displayId":0}' \
    "$NOVA2_API/api/v1/devices/$(devid)/command" | grep -q '"cid"'; then
  step_pass "send tap command"
else
  step_fail "send tap command"
fi

# Step 5: stream start -> when there is no MediaProjection consent the agent
# answers with the one-shot a11y screenshot fallback.
if api -X POST -H 'Content-Type: application/json' \
    -d '{"action":"start","maxFps":10,"maxBitrateKbps":2000}' \
    "$NOVA2_API/api/v1/devices/$(devid)/stream" >/dev/null; then
  step_pass "stream start"
else
  step_fail "stream start"
fi

# Step 6: screenshot poll (up to 20s)
shot=0
for i in $(seq 1 20); do
  code=$(api -o /tmp/nova2-e2e-shot.jpg -w '%{http_code}' \
    "$NOVA2_API/api/v1/devices/$(devid)/screenshot")
  if [[ "$code" = "200" && -s /tmp/nova2-e2e-shot.jpg ]]; then shot=1; break; fi
  sleep 1
done
[[ $shot -eq 1 ]] && step_pass "screenshot available" || step_fail "screenshot available"

api -X POST -H 'Content-Type: application/json' -d '{"action":"stop"}' \
  "$NOVA2_API/api/v1/devices/$(devid)/stream" >/dev/null || true

printf '\n[e2e] summary: %d pass, %d fail, %d skip\n' "$pass" "$fail" "$skip"
exit $((fail > 0))
