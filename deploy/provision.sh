#!/usr/bin/env bash
# provision.sh — single-command provisioning of a fresh device for nova2.
set -euo pipefail

VARIANT="release"
for arg in "$@"; do [[ "$arg" = "--debug" ]] && VARIANT="debug"; done
PKG="id.nova2.agent"
[[ "$VARIANT" = "debug" ]] && PKG="id.nova2.agent.debug"
A11Y="$PKG/id.nova2.agent.access.AgentAccessibilityService"
ADMIN="$PKG/id.nova2.agent.admin.AgentDeviceAdminReceiver"
RELEASE_APK="agent/app/build/outputs/apk/release/app-release.apk"
DEBUG_APK="agent/app/build/outputs/apk/debug/app-debug.apk"

SERVER=""
VARIANT="release"
SERIAL=""

usage() {
  cat <<EOF
Usage: provision.sh [--server ws://HOST:8080/gw] [--debug] [--uninstall] [serial]
Notes: --debug installs applicationId id.nova2.agent.debug (manifest suffix).

Provisions a connected device: installs the agent APK, grants permissions/appops,
enables the accessibility service, sets device owner (fresh device only),
configures the server URL and launches the agent.
EOF
}

log() { printf '[provision] %s\n' "$*"; }
fail() { printf '[provision] ERROR: %s\n' "$*" >&2; exit 1; }

while [[ $# -gt 0 ]]; do
  case "$1" in
    --server) SERVER="${2:?--server needs a URL}"; shift 2 ;;
    --debug) VARIANT="debug"; shift ;;
    --uninstall) UNINSTALL=1; shift ;;
    --help|-h) usage; exit 0 ;;
    -*) fail "unknown flag: $1" ;;
    *) SERIAL="$1"; shift ;;
  esac
done

adb_cmd() {
  if [[ -n "$SERIAL" ]]; then adb -s "$SERIAL" "$@"; else adb "$@"; fi
}

# 1. Resolve serial
resolve_serial() {
  if [[ -n "$SERIAL" ]]; then return; fi
  local list
  list=$(adb devices | awk 'NR>1 && $2=="device" {print $1}')
  local count
  count=$(printf '%s\n' "$list" | grep -c . || true)
  if [[ "$count" -eq 0 ]]; then fail "no connected device"; fi
  if [[ "$count" -gt 1 ]]; then
    fail "multiple devices connected; pass a serial. Devices:
$list"
  fi
  SERIAL="$list"
  log "using device: $SERIAL"
}
resolve_serial
if [[ "${UNINSTALL:-0}" = "1" ]]; then
  log "uninstalling $PKG from $SERIAL"
  adb_cmd uninstall "$PKG" || true
  # Clean settings written during provisioning.
  adb_cmd shell settings delete global nova2_server_url >/dev/null 2>&1 || true
  adb_cmd shell settings put secure accessibility_enabled 0 || true
  adb_cmd shell settings put secure enabled_accessibility_services "" || true
  log "uninstalled. (Device owner must be removed by factory reset.)"
  exit 0
fi
A=(adb -s "$SERIAL")
sh() { adb_cmd shell "$@"; }

# 2. Install APK
APK="$RELEASE_APK"; [[ "$VARIANT" = "debug" ]] && APK="$DEBUG_APK"
[[ -f "$APK" ]] || fail "APK not found: $APK (run deploy/push-agent.sh or gradle first)"
log "installing $APK"
adb_cmd install -r -g "$APK"

# 3. Runtime permissions not granted by -g
log "granting POST_NOTIFICATIONS"
sh pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || log "pm grant failed (older API?), continuing"

# 4. Appops
log "setting appops"
for op in SYSTEM_ALERT_WINDOW PROJECT_MEDIA GET_USAGE_STATS RECEIVE_SENSITIVE_NOTIFICATIONS MANAGE_EXTERNAL_STORAGE WRITE_SETTINGS; do
  sh appops set "$PKG" "$op" allow 2>/dev/null || log "appops $op not supported; ignored"
done
# ACCESS_RESTRICTED_SETTINGS exists only on Android 15+ (API 35+).
sh appops set "$PKG" ACCESS_RESTRICTED_SETTINGS allow 2>/dev/null \
  || log "ACCESS_RESTRICTED_SETTINGS not supported on this API level; ignored"

# Keep agent alive in doze.
sh dumpsys deviceidle whitelist "+$PKG" >/dev/null 2>&1 || log "deviceidle whitelist failed; battery optimizations may suspend the agent"

# 5. Accessibility service (append to existing list if any)
log "enabling accessibility service"
existing=$(sh settings get secure enabled_accessibility_services 2>/dev/null || echo "null")
if [[ "$existing" == "null" || "$existing" == "empty" || -z "$existing" ]]; then
  sh settings put secure enabled_accessibility_services "$A11Y"
elif [[ "$existing" != *"$A11Y"* ]]; then
  sh settings put secure enabled_accessibility_services "$existing:$A11Y"
fi
sh settings put secure accessibility_enabled 1

# 5b. Notification listener (PLAN-RAT R3)
log "enabling notification listener"
NL="$PKG/id.nova2.agent.notify.AgentNotificationListener"
nl_existing=$(sh settings get secure enabled_notification_listeners 2>/dev/null || echo "null")
if [[ "$nl_existing" == "null" || "$nl_existing" == "empty" || -z "$nl_existing" ]]; then
  sh settings put secure enabled_notification_listeners "$NL"
elif [[ "$nl_existing" != *"$NL"* ]]; then
  sh settings put secure enabled_notification_listeners "$nl_existing:$NL"
fi

# 6. Device owner (only on a truly fresh device)
if sh dumpsys device_policy | grep -q 'DeviceOwner'; then
  log "device owner already set"
elif sh dpm set-device-owner "$ADMIN"; then
  log "device owner set"
else
  log "WARNING: set-device-owner failed — device not fresh (existing accounts/owner)?"
  log "WARNING: skipping device owner; DPC-based drivers will be unavailable."
fi

# 7. Server URL (broadcast is a no-op if the agent lacks the receiver; the
#    settings entry is the fallback source the agent can read.)
if [[ -n "$SERVER" ]]; then
  log "configuring server URL: $SERVER"
  sh am broadcast -a id.nova2.agent.SET_SERVER -e url "$SERVER" || true
  sh settings put global nova2_server_url "$SERVER"
fi

# 8. Launch
log "launching agent"
sh am start -n "$PKG/id.nova2.agent.MainActivity" >/dev/null || \
  sh monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null

# 9. Verify
log "verification:"
sh dumpsys package "$PKG" | grep -E 'targetSdk|versionName' || true
if sh settings get secure enabled_accessibility_services | grep -q nova2; then
  log "SUCCESS: $PKG provisioned on $SERIAL"
else
  fail "accessibility service not enabled"
fi
