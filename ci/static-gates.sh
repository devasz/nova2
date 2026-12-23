#!/usr/bin/env bash
# ci/static-gates.sh — static verification gates on the release APK + code.
# Usage: static-gates.sh [path/to/app-release.apk]
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APK="${1:-$ROOT/agent/app/build/outputs/apk/release/app-release.apk}"
BT=/opt/android-sdk/build-tools/36.0.0
fails=0

log() { printf '[gates] %s\n' "$*"; }
gate_pass() { printf '[gates] PASS  %s\n' "$1"; }
gate_fail() { printf '[gates] FAIL  %s\n' "$1"; fails=$((fails+1)); }
gate_skip() { printf '[gates] SKIP  %s (%s)\n' "$1" "$2"; }

if [[ ! -f "$APK" ]]; then
  log "APK not found: $APK"
  exit 1
fi

# 1. apksigner verify
if [[ -x "$BT/apksigner" ]]; then
  if "$BT/apksigner" verify "$APK"; then gate_pass "apksigner verify"; else gate_fail "apksigner verify"; fi
else
  gate_fail "apksigner (build-tools missing at $BT)"
fi

# 2. zipalign -c -P 16 4
if [[ -x "$BT/zipalign" ]]; then
  if "$BT/zipalign" -c -P 16 4 "$APK"; then gate_pass "zipalign -P 16 4"; else gate_fail "zipalign -P 16 4"; fi
else
  gate_fail "zipalign (build-tools missing)"
fi

# 3. aapt badging targetSdk == 36 (apkanalyzer may be absent — skip loudly if aapt also missing)
if [[ -x "$BT/aapt" ]]; then
  sdk=$("$BT/aapt" dump badging "$APK" | sed -n 's/.*targetSdkVersion:'"'"'\([0-9]*\)'"'"'.*/\1/p')
  if [[ "$sdk" = "36" ]]; then
    gate_pass "targetSdkVersion=36"
  else
    gate_fail "targetSdkVersion=$sdk (expected 36)"
  fi
elif command -v apkanalyzer >/dev/null; then
  sdk=$(apkanalyzer manifest target-sdk "$APK")
  if [[ "$sdk" = "36" ]]; then gate_pass "targetSdkVersion=36"; else gate_fail "targetSdkVersion=$sdk (expected 36)"; fi
else
  log "WARNING: neither aapt nor apkanalyzer available — targetSdk gate SKIPPED, install build-tools 36.0.0"
  gate_skip "targetSdkVersion=36" "no aapt/apkanalyzer on this box"
fi

# 4. mobsfscan (skip + warn if not installed)
if command -v mobsfscan >/dev/null; then
  if (cd "$ROOT/agent" && mobsfscan --json); then gate_pass "mobsfscan"; else gate_fail "mobsfscan"; fi
else
  log "WARNING: mobsfscan not installed — Android source security scan SKIPPED (pip install mobsfscan)"
  gate_skip "mobsfscan" "not installed"
fi

# 5. go vet
if command -v go >/dev/null; then
  if (cd "$ROOT/server" && go vet ./...); then gate_pass "go vet"; else gate_fail "go vet"; fi
else
  gate_skip "go vet" "go not installed"
fi

# 6. shellcheck on our scripts
if command -v shellcheck >/dev/null; then
  if shellcheck "$ROOT"/deploy/*.sh "$ROOT"/e2e/*.sh "$ROOT"/e2e/scenarios/*.sh "$0"; then
    gate_pass "shellcheck"
  else
    gate_fail "shellcheck"
  fi
else
  log "WARNING: shellcheck not installed — shell lint SKIPPED (pacman -S shellcheck)"
  gate_skip "shellcheck" "not installed"
fi

printf '\n[gates] %d gate(s) failed\n' "$fails"
exit $((fails > 0))
