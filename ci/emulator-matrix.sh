#!/usr/bin/env bash
# ci/emulator-matrix.sh — run e2e against API 35/36/37 emulators.
# REQUIRES: emulator, avdmanager, system-images;android-35;google_apis;x86_64
# (and android-36 / android-37 equivalents) installed via sdkmanager.
# NOT run as part of normal CI; needs KVM and ~4 GB RAM per emulator.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_HOME:-/opt/android-sdk}"
APIS=(35 36 37)
FAILED=()

log() { printf '[emu-matrix] %s\n' "$*"; }

command -v adb >/dev/null || { log "ERROR: adb not available"; exit 1; }
[[ -x "$SDK/emulator/emulator" ]] || { log "ERROR: emulator not installed at $SDK/emulator"; exit 1; }
[[ -x "$SDK/cmdline-tools/latest/bin/avdmanager" ]] || {
  log "ERROR: avdmanager not installed (install cmdline-tools + system-images)"; exit 1;
}
AVDM="$SDK/cmdline-tools/latest/bin/avdmanager"
EMU="$SDK/emulator/emulator"
export ANDROID_HOME="$SDK"

start_emulator() {
  local api="$1" avd="nova2-e2e-api$1" port="$2" logf="/tmp/nova2-emu-api$1.log"
  log "creating AVD $avd (API $api)"
  echo no | "$AVDM" create avd -n "$avd" -k "system-images;android-$api;google_apis;x86_64" -d pixel || return 1
  log "booting $avd on port $port"
  "$EMU" -avd "$avd" -port "$port" -no-window -no-audio -gpu swiftshader_indirect -no-snapshot >"$logf" 2>&1 &
  local pid=$!
  local serial="emulator-$port"
  if ! adb -s "$serial" wait-for-device; then
    log "ERROR: emulator $serial did not come up (see $logf)"
    kill "$pid" 2>/dev/null
    return 1
  fi
  for _ in $(seq 1 180); do
    [[ "$(adb -s "$serial" shell getprop sys.boot_completed | tr -d '\r')" = "1" ]] && {
      log "boot completed: $serial"; echo "$pid"; return 0;
    }
    sleep 2
  done
  log "ERROR: $serial boot timed out (see $logf)"
  kill "$pid" 2>/dev/null
  return 1
}

port=5600
for api in "${APIS[@]}"; do
  port=$((port + 2))
  log "=== API $api ==="
  pid=$(start_emulator "$api" "$port") || { FAILED+=("api$api:boot"); continue; }
  serial="emulator-$port"
  if ANDROID_SERIAL="$serial" "$ROOT/e2e/run.sh"; then
    log "API $api: e2e PASS"
  else
    log "API $api: e2e FAIL"
    FAILED+=("api$api:e2e")
  fi
  log "tearing down $serial"
  adb -s "$serial" emu kill >/dev/null 2>&1 || kill "$pid" 2>/dev/null
  sleep 5
  "$SDK/cmdline-tools/latest/bin/avdmanager" delete avd -n "nova2-e2e-api$api" >/dev/null 2>&1 || true
done

if [[ ${#FAILED[@]} -gt 0 ]]; then
  log "FAILED: ${FAILED[*]}"
  exit 1
fi
log "all API levels passed"
