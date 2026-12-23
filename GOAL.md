# GOAL — Nova Device Lab Agent v2 (Android 15–17, December 2026)

Internal project. Build from scratch a self-hosted **Android device-lab remote-assistance and QA automation system**: an Android agent app + Go control server + web operator console. Devices are our own test devices in the lab; the app is installed over **adb**. No Google Play, no third-party cloud.

Deliverable: `nova2/` repo with `agent/` (Kotlin Android app), `server/` (Go), `panel/` (web console), `deploy/` (adb provisioning scripts), `e2e/`, `ci/`.

## Definition of done (v2.0)

- Fresh Android 16 device → one `deploy/provision.sh` → device registers and appears in the console.
- Operator opens the device: live screen view, tap/swipe/type/back/home, launch app.
- Reconnects after reboot, Doze and network changes.
- QA telemetry saved locally and synced in batches with acknowledgement.
- Enrolled device identity (Android Keystore + attestation), signed requests, certificate pinning.
- Tests green: static gates + emulator API 35/36/37 + one OEM device.

## 1. Fixed decisions

| Area | v2 decision |
|---|---|
| Install | `adb install` + `deploy/provision.sh` (pm grant, appops, settings, dpm set-device-owner) |
| Build | AGP 9.5, Gradle 9.9.4, Kotlin 2.5.0, JDK 21, minSdk 26, targetSdk 36, compileSdk 37, release keystore, APK signing v2/v3/v3.1 (v4 ready), R8 full mode, 16 KB alignment + `zipalign -P 16` |
| Code loading | single base DEX (R8). Optional: `DexClassLoader` from read-only files in app storage |
| Screen capture | `MediaProjection` + `MediaCodec` H.264 → `FrameRing` → WebSocket MVP / WebRTC WHIP; fallback `AccessibilityService.takeScreenshot` |
| Input | `InputDriver` interface: `AccessibilityDriver` (dispatchGesture, performGlobalAction, ACTION_SET_TEXT) / `ShellDriver` (adb `input`, Shizuku optional) / `DpcDriver` (DevicePolicyManager) |
| Permission setup | adb + device-owner hybrid: `pm grant`, `appops set`, `settings put secure`, `dpm`; capability probe; no per-OEM text walking |
| Reliability | WorkManager 2.12.0 + FGS `connectedDevice` + `onTimeout(int,int)` + `OnAlarmListener` (API 37); no `dataSync` FGS from `BOOT_COMPLETED`; handle Doze |
| Control channel | OkHttp 5.5.1 plain WebSocket + CBOR binary envelope; ping/pong; route tokens; reconnect with jitter |
| Auth | Android Keystore EC P-256 key; per-request signature (nonce + timestamp); enrollment with operator approval; server-side attestation (KeyMint) |
| TLS | `network_security_config` pin-set (2 SPKI + backup); CT ready; optional hybrid PQ X25519MLKEM768 via Conscrypt |
| Storage | Room + SQLCipher `net.zetetic:sqlcipher-android:4.21.0`; DataStore + Tink AEAD `datastore-tink:1.3.0`; `allowBackup=false` + `dataExtractionRules`; no PII in logs |
| Identity | CSPRNG install UUID + Keystore keypair |
| Telemetry | Transactional outbox + idempotency + ACK batching; redaction before write |
| Media | optional `MediaCapture` module (off by default) |
| Backend | Go gateway + NATS JetStream + Postgres + Centrifugo; media LiveKit or MediaMTX; web panel |
| Testing | static gates (`apksigner`, `zipalign -P 16`, `apkanalyzer`, `mobsfscan`) + Maestro + emulator API 35/36/37 |

## 2. Architecture

```
Android agent (Kotlin, targetSdk 36)
 ├─ AgentApp
 ├─ service/AgentForegroundService        FGS connectedDevice + onTimeout
 ├─ access/AgentAccessibilityService      tree, gesture, takeScreenshot fallback
 ├─ net/  WsGateway · Envelope(CBOR) · Enrollment · RequestSigner · CertPinner
 ├─ capture/ CaptureSource · MediaProjectionCapture · Encoder · FrameRing · StreamController
 ├─ input/ InputDriver { AccessibilityDriver | ShellDriver | DpcDriver }
 ├─ telemetry/ Db(SQLCipher) · Redactor · Outbox · SyncWorker
 ├─ identity/ DeviceIdentity · KeystoreKey
 ├─ lifecycle/ KeepAliveEngine · RecoveryPlanner
 ├─ media/ MediaCapture (optional)
 └─ admin/ AgentDeviceAdminReceiver (device-owner optional)

Server (Go)
  cmd/gateway · internal/{api,registry,session,auth,bus,audit} · NATS JetStream · Postgres · Centrifugo
  media: LiveKit or MediaMTX (WHIP/WHEP)

Panel (web) — device list, live screen, input, audit log
Deploy — deploy/provision.sh · verify.sh · push-agent.sh
```

## 3. Repo layout `nova2/`

```
nova2/
├─ agent/
│  ├─ settings.gradle.kts / build.gradle.kts / gradle.properties
│  ├─ app/build.gradle.kts
│  └─ app/src/main/kotlin/id/nova2/agent/
│      ├─ AgentApp.kt
│      ├─ service/AgentForegroundService.kt
│      ├─ access/AgentAccessibilityService.kt
│      ├─ net/{WsGateway,Envelope,CborCodec,Enrollment,RequestSigner,CertPinner}.kt
│      ├─ capture/{CaptureSource,MediaProjectionCapture,Encoder,FrameRing,StreamController}.kt
│      ├─ input/{InputDriver,AccessibilityDriver,ShellDriver,DpcDriver}.kt
│      ├─ telemetry/{Db,Redactor,Outbox,SyncWorker}.kt
│      ├─ identity/{DeviceIdentity,KeystoreKey}.kt
│      ├─ lifecycle/{KeepAliveEngine,RecoveryPlanner}.kt
│      ├─ media/MediaCapture.kt
│      └─ admin/AgentDeviceAdminReceiver.kt
│   app/src/main/res/xml/{network_security_config,data_extraction_rules}.xml
│   app/src/main/AndroidManifest.xml
├─ server/   (Go)  cmd/gateway, internal/{api,registry,session,auth,bus,audit}
├─ panel/    (web) device list, live view, input, audit
├─ deploy/   provision.sh, verify.sh, push-agent.sh
├─ e2e/      scenario scripts
└─ ci/       build + static gates
```

## 4. Milestones (in order)

### M0 — Scaffold (½ day)
Gradle version catalog, AGP 9.5, Kotlin 2.5.0, JDK 21, minSdk 26 / target 36 / compile 37. Release signing keystore (v2/v3/v3.1), no debug cert in release.
**Acceptance:** `./gradlew assembleRelease` yields a signed APK; `apksigner verify --print-certs` shows our keystore; `zipalign -c -P 16 4` passes; `adb install -r` works; `dumpsys package` shows targetSdk 36.

### M1 — Control channel MVP
`WsGateway` (OkHttp 5.5.1, plain WebSocket), `Envelope` CBOR (version, type, seq, routeGeneration, deviceId, ts, nonce, correlationId, payload), ping/pong. Reconnect backoff + jitter; avoid `scheduleAtFixedRate` (API 36 semantics) → Handler/coroutine.
**Acceptance:** connects to local gateway; `hello`/`ping` check; disconnect/reconnect recovers; no token in URL query.

### M2 — Capture MVP
`MediaProjectionCapture`: FGS type `mediaProjection` + permission, `registerCallback()` **before** `createVirtualDisplay()`, handle `onCapturedContentResize/Visibility`, cleanup on `onStop()`. `Encoder` MediaCodec H.264, `FrameRing` ring buffer (IDR + config for late join). Fallback `takeScreenshot` (rate-limited).
**Acceptance:** panel receives frames ≥15 fps on LAN; stop → cleanup; no crash API 35–37.

### M3 — Input MVP
`AccessibilityDriver`: `dispatchGesture` (CLICK/LONG_CLICK/SWIPE/GESTURE), `performGlobalAction` (BACK/HOME/RECENTS), `ACTION_SET_TEXT`. `ShellDriver` (adb `input`, Shizuku optional) fallback where accessibility is awkward (Compose/Flutter). `DpcDriver`: `lockNow`, `setKeyguardDisabled`, `setStatusBarDisabled`, LockTask.
**Acceptance:** click/swipe/text/back work; input works after reboot; coordinates follow display_id/rotation/size.

### M4 — Accessibility + provisioning
Service manifest + `accessibility-service` config; capability probe. `deploy/provision.sh`: `adb install` → `pm grant` → `appops set` (SYSTEM_ALERT_WINDOW, PROJECT_MEDIA, GET_USAGE_STATS, RECEIVE_SENSITIVE_NOTIFICATIONS) → `appops set <pkg> ACCESS_RESTRICTED_SETTINGS allow` → `settings put secure enabled_accessibility_services <pkg>/.AgentAccessibilityService` → `dpm set-device-owner <pkg>/.AgentDeviceAdminReceiver` (fresh device only) → `am start`.
**Acceptance:** fresh device → one command → service bound; `dumpsys` check passes.

### M5 — Lifecycle
`KeepAliveEngine`: WorkManager 2.12.0 periodic + expedited; FGS `connectedDevice` + `onTimeout`; `OnAlarmListener` (API 37+); reconnect policy; `device_revoked` stops recovery. Handle boot (no forbidden FGS from BOOT_COMPLETED), Doze (`adb shell dumpsys deviceidle force-idle`), OEM killers (One UI/HyperOS/ColorOS/OriginOS/MagicOS).
**Acceptance:** recovers after force-idle, after reboot, after process kill; no crash API 35–37.

### M6 — Telemetry + storage
Room + SQLCipher 4.21.0; tables `ui_event`, `input_event`, `touch_event`, `app_usage` (+ `id`, `synced`). `Redactor` (password/OTP fields + package deny-list) before write; transactional outbox + idempotency; `SyncWorker` batch ACK. DataStore + Tink AEAD; `allowBackup=false`; `dataExtractionRules`; logs without device id.
**Acceptance:** offline → reconnect → ACK; DB encrypted; grep logcat for PII is empty.

### M7 — Identity + crypto
`KeystoreKey` EC P-256 (`setAttestationChallenge` for attestation); `DeviceIdentity` CSPRNG UUID. Enrollment: device pubkey → operator approve → server stores; per-request signature + nonce/timestamp. NSC pin-set 2 SPKI + backup; CT ready; optional hybrid PQ via Conscrypt.
**Acceptance:** replay rejected; pinning active; revocation ≤ N seconds; attestation validated server-side.

### M8 — Server + panel MVP
Go gateway: WebSocket + HTTP API, auth, registry (Postgres), route token + generation. NATS JetStream for command/event; Centrifugo fan-out; immutable audit log. Panel: device list, live screen, input, audit.
**Acceptance:** 10 agents connect; one operator takes over; route change mid-stream; 100-device register test.

### M9 — Streaming upgrade
WebRTC (WHIP RFC 9725 / LiveKit) + H.264; WebTransport/HTTP3 later. Target: LAN < 200 ms end-to-end, LTE < 500 ms.

### M10 — Hardening + test matrix
16 KB ELF alignment; `zipalign -P 16`; API 37 audit (resizability sw≥600dp, static final, MessageQueue reflection, `isImportantWhileForeground`). Static gates: apksigner verify, apkanalyzer, mobsfscan, lint. Matrix: API 35/36/37 × Pixel + 1 OEM skin; Maestro/UiAutomator; reset device.

## 5. Task checklist for omp

- [ ] T01 scaffold Gradle + signing + CI
- [ ] T02 WsGateway + Envelope CBOR + reconnect
- [ ] T03 gateway Go echo + registry skeleton
- [ ] T04 MediaProjectionCapture + FGS mediaProjection
- [ ] T05 MediaCodec H.264 + FrameRing + send frames
- [ ] T06 panel live view
- [ ] T07 AccessibilityDriver (gesture/global/text)
- [ ] T08 ShellDriver + DpcDriver
- [ ] T09 AgentAccessibilityService + provision.sh
- [ ] T10 KeepAliveEngine + WorkManager + alarms
- [ ] T11 Room+SQLCipher + outbox + SyncWorker
- [ ] T12 Redactor + DataStore Tink + allowBackup
- [ ] T13 KeystoreKey + DeviceIdentity + enrollment
- [ ] T14 RequestSigner + pinning + attestation server
- [ ] T15 route token + generation + audit
- [ ] T16 WebRTC/WHIP streaming
- [ ] T17 static gates + Maestro + matrix
- [ ] T18 API 37 audit + 16 KB + cleanup

## 6. Technical gotchas (check before release)

- [ ] FGS `dataSync`/`mediaProcessing` timeouts API 35 (6 h/24 h) — use `connectedDevice` or `onTimeout` properly.
- [ ] `BOOT_COMPLETED` must not start forbidden FGS types.
- [ ] MediaProjection token is single-use; `registerCallback` before `createVirtualDisplay`; FGS type + permission.
- [ ] Android 15 (API 35): `ACCESS_RESTRICTED_SETTINGS` appop before enabling accessibility.
- [ ] Android 17: planned default-on Certificate Transparency (NSC for lab CA), `ACCESS_LOCAL_NETWORK`, resizability sw≥600dp, `OnAlarmListener`.
- [ ] `scheduleAtFixedRate` API 36 collapse → use normal timer.
- [ ] `androidx.security:security-crypto` deprecated → DataStore + Tink.
- [ ] 16 KB page-size (ELF + `zipalign -P 16` + NDK r28+).
- [ ] No Play: Play Integrity not the main path; use KeyMint attestation.
- [ ] Privacy Sandbox on Android deprecated (17 Oct 2025); GAID still present.
- [ ] scrcpy v5.x (not 3.x).

## 7. Workspace note

Work only inside this repository (`nova2/`). Do not read or depend on directories outside it.
