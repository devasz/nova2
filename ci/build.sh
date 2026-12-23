#!/usr/bin/env bash
# ci/build.sh — full build: agent (release), server (go), panel (node tests).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-27-openjdk}"
export ANDROID_HOME="${ANDROID_HOME:-/opt/android-sdk}"
export PATH="$ANDROID_HOME/build-tools/36.0.0:$ANDROID_HOME/platform-tools:$PATH"

log() { printf '[ci/build] %s\n' "$*"; }

log "building agent (assembleRelease)"
(cd "$ROOT/agent" && ./gradlew assembleRelease)

log "building server (go build ./...)"
(cd "$ROOT/server" && go build ./...)

if command -v node >/dev/null; then
  log "running panel tests"
  (cd "$ROOT/panel" && node --test test/)
else
  log "node not installed; skipping panel tests"
fi

log "build complete"
