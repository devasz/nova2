#!/usr/bin/env bash
# verify.sh — read-only checks of the nova2 agent provisioning. Exits non-zero on FAIL.
set -euo pipefail

PKG="id.nova2.agent"
SERIAL=""

usage() { echo "Usage: verify.sh [serial]"; }
[[ "${1:-}" == "--help" ]] && { usage; exit 0; }
[[ $# -gt 0 ]] && SERIAL="$1"

fails=0
pass() { printf 'PASS  %s\n' "$1"; }
do_fail() { printf 'FAIL  %s\n' "$1"; fails=$((fails+1)); }

sh() { if [[ -n "$SERIAL" ]]; then adb -s "$SERIAL" shell "$@"; else adb shell "$@"; fi; }

# 1. Device connected
if adb get-state >/dev/null 2>&1; then pass "device connected"; else do_fail "device connected"; fi

# 2. Package installed
if sh pm path "$PKG" >/dev/null 2>&1; then pass "package installed"; else do_fail "package installed"; fi

# 3. Accessibility enabled
if sh settings get secure enabled_accessibility_services 2>/dev/null | grep -q nova2 \
   && [[ "$(sh settings get secure accessibility_enabled 2>/dev/null)" = "1" ]]; then
  pass "accessibility service enabled"
else
  do_fail "accessibility service enabled"
fi

# 4. Appops
for op in SYSTEM_ALERT_WINDOW GET_USAGE_STATS; do
  if sh appops get "$PKG" "$op" 2>/dev/null | grep -q allow; then
    pass "appop $op"
  else
    do_fail "appop $op"
  fi
done

# 5. Device owner (informational: not required for basic operation)
if sh dumpsys device_policy 2>/dev/null | grep -q 'DeviceOwner'; then
  pass "device owner present"
else
  printf 'WARN  device owner not set (optional, needed for DPC drivers)\n'
fi

# 6. Doze whitelist
if sh dumpsys deviceidle whitelist 2>/dev/null | grep -q "$PKG"; then
  pass "deviceidle whitelist contains $PKG"
else
  do_fail "deviceidle whitelist contains $PKG (provision.sh runs: dumpsys deviceidle whitelist +$PKG)"
fi

printf '\n%s\n' "$((fails)) check(s) failed"
exit $((fails > 0))
