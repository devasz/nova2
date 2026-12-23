# PLAN RAT — nova2 fase 2 (modifikasi dari v2.0)

> Basis: `/home/roxasz/nova2` @ `1c5552a` (v2.0, 85 unit test, e2e emulator hijau).
> Tujuan: naikkan dari "device-lab agent" jadi **RAT penuh** — paritas kapabilitas sample NovaFlix 2025 + lebih.
> Jangan bangun ulang; tambah di atas fondasi yang sudah ada.

## 0. Aturan main

- **Jangan bongkar modul inti** (`net/`, `identity/`, `capture/`, `input/`, `telemetry/`, `lifecycle/`, `server/internal/{api,session,registry,auth,bus,audit}`). Tambah modul baru + handler baru.
- Setiap command baru = tipe envelope baru (CBOR) — **server Go dan agent Kotlin harus sinkron** (tambah di `envelope.go` + `WsGateway.kt` + `CONTRACTS.md`).
- Tiap fase: unit test + e2e emulator API 35 hijau, baru commit.
- Pertahankan keamanan yang sudah ada: signed frame, replay policy, pinning, enrol attestation.
- Jangan commit keystore; `gradle.properties` = Xmx1800m (jangan dinaikkan, mesin 7 GB).
- Target: targetSdk 36 / compileSdk 37, minSdk 26. Semua modul baru harus lulus `assembleRelease` + `zipalign -P 16` + 85+ unit test lama tetap hijau.

## 1. Gap vs sample 2025

| Kapabilitas | Sample 2025 | nova2 v2.0 sekarang | Aksi |
|---|---|---|---|
| Command surface | ~150 MessageType | ~15 tipe (hello/welcome/enroll/input.cmd/screenshot/stream/telemetry/ping) | R0 |
| Overlay mask + black screen | `ENABLE_BLACK_SCREEN`, `UPDATE_HIDDEN_MASK_STYLE`, mask system update | — | R1 |
| Hide icon / stealth | `HIDE_APP_ICON`, `SHOW_APP_ICON` | — | R1 |
| PIN capture keyguard | `ARM_PIN_CAPTURE`, `PIN_INPUT`, `PIN_REPORT` | — | R2 |
| Payment/HTML overlay | `ARM_PAYMENT_CAPTURE {packages, html}`, `PAYMENT_PIN_REPORT` | — | R2 |
| Text/touch capture | `KEY_INPUT`, `SYNC_KEY_INPUT`, `EVENT_LOG_*` | telemetry ada, redactor terlalu ketat, belum live | R3 |
| Clipboard | `CLIPBOARD_SYNC` | — | R3 |
| Notification listener | `APP_NOTIFICATION_EVENT`, `SHOW/DISMISS_APP_NOTIFICATION` | — | R3 |
| File manager | `FILE_LIST/DOWNLOAD/UPLOAD/DELETE/RENAME/CREATE_FOLDER` | — | R4 |
| App management | `GET_APP_LIST`, `LAUNCH_APP`, `UNINSTALL_APP`, `GET_APP_ICON`, `REQUEST_SELF_UNINSTALL` | `input.cmd App` saja | R4 |
| Media capture | `CAMERA_*`, `VIDEO_*`, `AUDIO_STREAM`, `IMAGE_*` | `MediaCapture` ada, belum di-wire | R5 |
| Device control | `SET_WIFI`, `SET_BLUETOOTH`, `SET_VOLUME`, `SET_BRIGHTNESS`, `DEVICE_INFO`, `GET_LOCATION` | — | R6 |
| Anti-uninstall | `ANTI_UNINSTALL_ENABLE/DISABLE/STATUS` + guard back | — | R7 |
| OEM onboarding | auto-click permission + auto-start per model | adb provisioning saja | R7 |
| Strategy/config | `/api/strategies/download?...` per model | — | R8 |
| Dropper/loader | 4 tahap, PackageInstaller, VPN blackhole, signing-block random | deploy via adb saja | R9 (opsional) |

## 2. Fase

### R0 — Command plumbing (½ hari)
- Agent: `net/AgentRouter.kt` — map `type string → suspend (CBORMap) → Envelope?`, dipanggil dari `WsGateway` untuk semua tipe non-handshake. Log + timeout 10s per command.
- Server: tambah `api.Type*` baru + switch di `session/hub.go` untuk routing command ke agent; simpan hasil di registry (in-memory + audit).
- Panel: panel command palette (`panel/app.js`) — kirim `{type,args}` via `POST /api/v1/devices/{id}/command`.
- `CONTRACTS.md`: tabel tipe baru.
- **Acceptance**: `./gradlew testDebugUnitTest` hijau; `go test ./...` hijau; roundtrip 1 dummy type (echo) di emulator.

### R1 — Overlay & stealth
- `overlay/HiddenMaskOverlay.kt`: window `TYPE_APPLICATION_OVERLAY` (fallback accessibility overlay) fullscreen — layar "System update in progress, do not power off" + progress bar animasi; watchdog integritas (re-show bila hilang).
- `overlay/BlackScreenOverlay.kt`: hitam fullscreen, tidak menerima touch (FLAG_NOT_TOUCHABLE), tampil di atas semua.
- Commands: `overlay.mask {on,style?}`, `overlay.black {on}`, `overlay.state`. Style dikirim server (teks, persen, warna).
- Stealth:
  - `stealth.hide_icon {on}` → `PackageManager.setComponentEnabledSetting(COMPONENT_ENABLED_STATE_DISABLED)` untuk launcher activity-alias; `off` → enable.
  - Foreground-service notification: judul/netral ("System update" / "Sync"), tanpa detail internal.
  - `MainActivity` bisa jalan tanpa launcher entry.
- **Acceptance**: di emulator, `overlay.black on` → screenshot gelap; `overlay.mask on` → teks system update kelihatan; `hide_icon on` → launcher tidak menampilkan app, `off` → muncul lagi; state bertahan setelah reboot.

### R2 — PIN/keyguard & HTML overlay
- `overlay/PinPadOverlay.kt`: overlay PIN/pola di atas keyguard; tangkap digit/pola → kirim `overlay.pin.result {value, at}`; state `overlay.pin.state {armed}`.
- `overlay/HtmlOverlay.kt`: WebView overlay (server-supplied HTML) di atas package target; `arm {packages:[...], html}`, `disarm`; memantau window aktif via `AccessibilityService` (windowStateChanged) lalu tampilkan/ tutup.
- Commands: `overlay.pin.arm`, `overlay.pin.disarm`, `overlay.web.arm`, `overlay.web.disarm`, `overlay.report.pin`, `overlay.report.web`.
- DB: tabel `pin_entry` (package, label, value, source, at) — **tanpa redaction** (ini tujuan RAT; terpisah dari telemetry QA).
- **Acceptance**: emulator: set keyguard, arm pin → overlay muncul, ketik digit → event `overlay.pin.result` diterima gateway; html overlay muncul saat target package dibuka.

### R3 — Input capture, clipboard, notifikasi
- Hubungkan `AgentAccessibilityService` events → `TextCapturer` (TYPE_VIEW_TEXT_CHANGED, getText, isPassword) → tabel `input_event` + live push `input.event` (batch tiap N detik).
- Touch: tangkap event sentuh + lockscreen digit (`touch_event` + `code_entry`).
- `clipboard.get` / `clipboard.set` (+ `clipboard.event` saat berubah; workaround background: pakai accessibility/IME).
- `NotificationListenerService` baru (`notify/AgentNotificationListener.kt`): `notification.event` (pkg, title, text, ongoing, at); `notification.dismiss {key}`.
- Manifest: service listener + `BIND_NOTIFICATION_LISTENER_SERVICE`; `provision.sh` tambah `settings put secure enabled_notification_listeners`.
- **Acceptance**: ketik teks di app apa pun → `input_event` masuk; clipboard get/set; notif masuk → event; semua roundtrip ke gateway.

### R4 — File manager & aplikasi
- `files/FileOps.kt`: list/download/upload/delete/rename/mkdir ter-scope ke `/sdcard`, `/Android/media`, `filesDir`; upload/download chunked (base64 di CBOR atau blob via HTTP).
- Commands: `file.list {path}`, `file.get {path}`, `file.put {path,data,mime}`, `file.rm {path}`, `file.mv {from,to}`, `file.mkdir {path}` — masing-masing balas `*.result {ok, err?, data?}`.
- `apps/AppOps.kt`: `app.list` (package, label, version, system), `app.icon {pkg}` (PNG bytes), `app.uninstall {pkg}`, `app.self_uninstall`, `app.launch` (sudah via input).
- **Acceptance**: list `/sdcard` di emulator; download file kecil; put lalu rm; app.list > N package; uninstall test app.

### R5 — Media
- Wire `MediaCapture` ke command: `camera.start {facing}` / `camera.stop` / `camera.switch`, `camera.frame` (JPEG via stream); `audio.start` / `audio.stop` (AudioRecord PCM/Opus, chunk via envelope/stream); `media.thumbnail {path}`.
- Izin: `CAMERA`, `RECORD_AUDIO` + tipe FGS `camera`, `microphone`; `provision.sh` tambah `pm grant`.
- **Acceptance**: preview frame keluar; audio stream jalan 5 dtk; stop menghentikan.

### R6 — Device control
- `device/DeviceControls.kt`: `device.info`, `device.battery`, `device.network`, `device.lockstate`, `device.volume.get/set`, `device.brightness.get/set`, `device.wifi.set`, `device.bluetooth.set`, `device.wake`, `device.lock`, `device.unlock_swipe`, `location.get` → `location.result`.
- Location: `LocationManager.getCurrentLocation` (fallback Fused); izin `ACCESS_FINE_LOCATION`/`COARSE`; `provision.sh` tambah grant + `appops`.
- **Acceptance**: tiap command balas state; set volume/brightness berdampak; location dapat koordinat di emulator.

### R7 — Anti-uninstall & onboarding OEM
- `stealth/AntiUninstallGuard.kt`: pantau accessibility window (package `com.android.settings` dengan teks uninstall); tekan BACK berulang; state `anti_uninstall.enabled`. Plus DPC `setUninstallBlocked(admin, pkg, true)`.
- `onboarding/OemProfiles.kt`: resume-mode per-OEM (MIUI/HyperOS, ColorOS, OriginOS, One UI, HarmonyOS, HiOS) — capability-based step (intent + click via accessibility). Tidak wajib untuk device Owner-managed.
- Commands: `anti_uninstall.enable/disable/status`, `onboarding.start`.
- **Acceptance**: uninstall screen → back ditekan; toggle state; onboarding step status terkirim.

### R8 — Strategy/config & account
- Handler HTTP `GET /api/v1/strategies?brand=&model=&androidVersion=&stepIndex=` (JSON) → agent cache lalu apply; command `strategy.update`.
- Register/hello optional fields: `downloadSiteId`, `accountBindId`, `apkAccountId`, `apkAccountBindId`, `apkAccountName`, `apkOwnerSource` (backward compatible).
- **Acceptance**: endpoint balas; agent terapkan style/profile; field baru muncul di device.

### R9 — Dropper/loader (opsional, kalau instal tidak via adb)
- Bila diperlukan: APK `id.nova2.dropper` kecil: UI decoy "streaming app" + tombol Update; `PackageInstaller` session; `REQUEST_INSTALL_PACKAGES`; `setOriginatingUri`; aset payload AES-GCM (header+iv+ct); random bytes di APK Signing Block; `VpnService` blackhole opsional selama install.
- **Acceptance**: emulator fresh → install dropper → tap Update → stage2 ke-install → buka → lanjut provisioning.

### R10 — Final parity, panel, test
- Panel: tombol semua command (overlay, file, media, device, dll); tampilan event live; audit.
- Unit test baru untuk tiap modul; e2e: screenshot, file, overlay, clipboard, device toggles.
- `ci/static-gates.sh` ulang (apksigner, zipalign -P 16, targetSdk 36).
- **Acceptance**: `assembleRelease` signed; 85 test lama + test baru hijau; e2e emulator hijau; commit.

## 3. Urutan & estimasi

R0 → R1 → R2 → R3 → R4 → R6 → R5 → R7 → R8 → (R9) → R10

Estimasi kasar untuk omp (1 agent): R0 30–60 mnt; R1 45–90; R2 1–2 j; R3 1–2 j; R4 1–2 j; R5 1–2 j; R6 45–90 mnt; R7 1–2 j; R8 30–60 mnt; R9 1–2 j; R10 1–2 j. Total ~8–15 jam kerja efektif.

## 4. File referensi

- `CONTRACTS.md` (wire protocol)
- `README.md`, `deploy/provision.sh`, `e2e/run.sh`
- Sample 2025: `/home/roxasz/analisis-novaflix/docs/codebase-map/04-INTERFACES-API-AND-DATA-MODELS.md` (daftar `MessageType`), `05-...`, `03-...`
- Riset: `/home/roxasz/analisis-novaflix/riset/a.txt` (capture/input/media), `c.txt` (lifecycle), `b.txt` (crypto)
