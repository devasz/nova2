#!/usr/bin/env bash
# push-agent.sh — build the agent APK and install it on connected device(s).
set -euo pipefail

VARIANT="release"
TARGETS=()   # empty = all connected devices

usage() { echo "Usage: push-agent.sh [--debug] [--all] [serial ...]"; }

while [[ $# -gt 0 ]]; do
  case "$1" in
    --debug) VARIANT="debug"; shift ;;
    --all) shift ;;
    --help|-h) usage; exit 0 ;;
    -*) echo "unknown flag: $1" >&2; exit 2 ;;
    *) TARGETS+=("$1"); shift ;;
  esac
done

if [[ -z "${JAVA_HOME:-}" ]]; then
  export JAVA_HOME=/usr/lib/jvm/java-27-openjdk
fi
: "${ANDROID_HOME:=/opt/android-sdk}"
export ANDROID_HOME

cd "$(dirname "$0")/../agent"
case "$VARIANT" in
  debug) ./gradlew assembleDebug ;;
  release) ./gradlew assembleRelease ;;
esac
cd - >/dev/null

APK="agent/app/build/outputs/apk/$VARIANT/app-$VARIANT.apk"
[[ -f "$APK" ]] || { echo "APK not built: $APK" >&2; exit 1; }

BT=/opt/android-sdk/build-tools/36.0.0
[[ -x "$BT/apksigner" ]] && "$BT/apksigner" verify --print-certs "$APK" \
  || echo "[push-agent] WARNING: apksigner unavailable or verify failed" >&2

# Install targets: explicit serials, else every connected device.
if [[ ${#TARGETS[@]} -eq 0 ]]; then
  mapfile -t TARGETS < <(adb devices | awk 'NR>1 && $2=="device" {print $1}')
  if [[ ${#TARGETS[@]} -eq 0 ]]; then
    echo "no connected devices" >&2
    exit 1
  fi
fi

rc=0
for s in "${TARGETS[@]}"; do
  echo "[push-agent] installing on $s"
  if adb -s "$s" install -r -g "$APK"; then
    echo "[push-agent] OK: $s"
  else
    echo "[push-agent] FAILED: $s" >&2
    rc=1
  fi
done
exit $rc
