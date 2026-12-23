# nova2 — Cross-Slice Contracts

Single source of truth for wire format, APIs, and file ownership. Every slice implements exactly these; changes here propagate to all owners.

## 0. Identity & base config

- Package: `id.nova2.agent` (applicationId). Kotlin package root: `id.nova2.agent`.
- Server base URL (lab default): `ws://10.0.2.2:8080/gw` for emulators; overridable via `deploy/provision.sh --server URL` writing `datastore` prefs (never a URL query param on WS).
- `deviceId`: CSPRNG UUIDv4 generated once, stored in Tink-encrypted DataStore. 36-char string, lowercase.
- Panel talks to gateway HTTP API only (`/api/v1/...`), live media via gateway WS relay.

## 1. WS envelope (CBOR, binary frames)

All agent↔gateway frames are binary CBOR maps (major type 5). Keys as text strings.

```
Envelope {
  "v": 2,                 # protocol version, int
  "t": "<type>",          # string, see table
  "seq": uint,            # monotonic per device connection, starts 0
  "d": "<deviceId>",      # string
  "ts": int64,            # unix millis
  "n": "<nonce>",         # 16-char hex, random per frame
  "cg": uint,             # routeGeneration (0 = none)
  "cid": "<correlationId>"# optional string, echoes request
  "sig": bstr,            # ECDSA-SHA256(deviceKey, signBytes) — present when authenticated (after hello)
  "p": any                # payload, type-specific
}
```

`sig` covers the concatenation: `utf8(v | t | seq | d | ts | n | cg | cid) + raw(payload bytes if p is bstr else canonical CBOR of p)`. Server verifies with enrolled pubkey; unauthenticated frames before enrollment carry no sig and are limited to `hello`/`enroll`.

### Frame types

| t | dir | p | notes |
|---|---|---|---|
| `hello` | a→s | `{"proto":2,"device":{"model":str,"manufacturer":str,"sdkInt":int,"appVer":str}}` | first frame after open |
| `welcome` | s→a | `{"routeGeneration":uint,"session":"<id>","enrolled":bool}` | ack, sets routeGeneration |
| `ping`/`pong` | both | null (absent `p`) | 20s keepalive both sides |
| `enroll.request` | a→s | `{"pubkey":bstr(SPKI DER),"attest":bstr(attestation chain CBOR array of bstr) or null}` | |
| `enroll.pending` | s→a | null | approval required |
| `enroll.granted` | s→a | `{"deviceId":"<uuid assigned/confirmed>"}` | |
| `enroll.denied` | s→a | `{"reason":str}` | |
| `device_revoked` | s→a | `{"reason":str}` | agent stops reconnect, wipes session keys |
| `stream.start` | s→a | `{"codec":"h264","maxFps":int,"maxBitrateKbps":int,"displayId":int}` | agent starts capture |
| `stream.stop` | s→a | null | |
| `stream.frame` | a→s | `{"f":uint,"key":bool,"ts":int64,"b":bstr}` | capped 4 MiB per frame |
| `input.cmd` | s→a | `{"kind":"tap"\|"long"\|"swipe"\|"text"\|"key"\|"global"\|"app",...}` | see Input |
| `input.result` | a→s | `{"ok":bool,"err":str?}` | |
| `telemetry.batch` | a→s | `{"batchId":"<uuid>","events":[{...event...}]}` | ≤500 events, ≤256 KiB |
| `telemetry.ack` | s→a | `{"batchId":"<uuid>"}` | |
| `screenshot` | a→s (fallback) | `{"ts":int64,"b":bstr(jpeg)}` | rate-limited 1/s |
| `probe.reply` | a→s | `{"caps":{"a11y":bool,"dpc":bool,"shell":bool,"projection":bool}}` | reply to server probe |
| `overlay.mask` | s→a | `{"on":bool,"title":str?,"sub":str?,"progress":int?}` | R1 full-screen "System update" mask |
| `overlay.black` | s→a | `{"on":bool}` | R1 black screen overlay (touch passes through) |
| `overlay.state` | a→s | `{"mask":bool,"black":bool,"canDraw":bool,"iconHidden":bool}` | reply to overlay/stealth commands |
| `stealth.hide_icon` | s→a | `{"on":bool}` | R1 toggles the `LauncherEntry` alias |
| `stealth.result` | a→s | `{"ok":bool,"hidden":bool}` | |
| `overlay.pin.arm` | s→a | `{"title":str?}` | R2 PIN pad overlay (keyguard-capable) |
| `overlay.pin.disarm` | s→a | null | |
| `overlay.pin.state` | a→s | `{"armed":bool}` | |
| `overlay.pin.result` | a→s | `{"value":str,"ts":int64}` | on OK press |
| `overlay.web.arm` | s→a | `{"packages":[str],"html":str}` | R2 WebView overlay shown while a listed package is foreground |
| `overlay.web.disarm` | s→a | null | |
| `overlay.web.state` | a→s | `{"armed":bool,"packages":int}` | |
| `overlay.web.result` | a→s | `{"value":str,"ts":int64}` | page calls `window.Nova2.submit(v)` |
| `clipboard.get` | s→a | null | R3 read clipboard → `clipboard.result` |
| `clipboard.set` | s→a | `{"text":str}` | R3 set clipboard → `clipboard.result` |
| `clipboard.result` | a→s | `{"text":str}` or `{"ok":bool}` | |
| `input.event` | a→s | `{"pkg":str,"text":str,"password":bool,"ts":int64}` | R3 live text capture |
| `notification.event` | a→s | `{"pkg":str,"title":str,"text":str,"ongoing":bool,"ts":int64}` | R3 NotificationListener |
| `file.list` | s→a | `{"path":str}` | R4 → `file.result` `{op,ok,entries:[{name,dir,size,mtime}]}` |
| `file.get` | s→a | `{"path":str}` | → `file.result` `{ok,data:bstr,size}` (≤2 MiB) |
| `file.put` | s→a | `{"path":str,"data":bstr}` | → `file.result` `{ok,size}` |
| `file.rm` | s→a | `{"path":str}` | delete (recursive) → `file.result` |
| `file.mv` | s→a | `{"path":str,"to":str}` | rename/move → `file.result` |
| `file.mkdir` | s→a | `{"path":str}` | mkdirs → `file.result` |
| `file.result` | a→s | `{"op":str,"ok":bool,...}` | |
| `app.list` | s→a | null | R4 → `app.list.result` `{ok,apps:[{pkg,label,version,system}]}` |
| `app.icon` | s→a | `{"pkg":str}` | → `app.icon.result` `{ok,data:bstr(png)}` |
| `app.uninstall` | s→a | `{"pkg":str}` | → `app.uninstall.result` `{ok}` (requested) |
| `app.self_uninstall` | s→a | null | → `app.uninstall.result` |

R6 device control (each `s→a` command replies `*.result`):

| type | args | result |
|---|---|---|
| `device.info` | null | `device.info.result` `{manufacturer,model,device,sdk,release,width,height,density,locale,uptimeMs}` |
| `device.battery` | null | `device.battery.result` `{level,charging}` |
| `device.network` | null | `device.network.result` `{connected,wifi,cellular,vpn}` |
| `device.lockstate` | null | `device.lockstate.result` `{keyguardLocked,interactive}` |
| `device.volume.get` | null | `device.volume.result` `{level,max}` |
| `device.volume.set` | `{level:int}` | `device.volume.result` `{ok}` |
| `device.brightness.get` | null | `device.brightness.result` `{value}` |
| `device.brightness.set` | `{level:int}` | `device.brightness.result` `{ok}` |
| `device.wifi.set` | `{on:bool}` | `device.wifi.result` `{ok}` |
| `device.bluetooth.set` | `{on:bool}` | `device.bluetooth.result` `{ok}` |
| `device.wake` | null | `device.wake.result` `{ok}` |
| `device.lock` | null | `device.lock.result` `{ok}` |
| `device.unlock_swipe` | null | `device.unlock.result` `{ok}` |
| `location.get` | null | `location.result` `{ok,lat,lon,acc,ts}` |

R5 media:

| type | args | result |
|---|---|---|
| `camera.shot` | `{front:bool?}` | `camera.frame` `{ok,err?,data:bstr(jpeg)}` |
| `audio.start` | null | `audio.state` `{recording:bool}` then `audio.chunk` `{data:bstr(pcm16),ts}` |
| `audio.stop` | null | `audio.state` `{recording:false}` |

R7 anti-uninstall:

| type | args | result |
|---|---|---|
| `anti_uninstall.enable` | null | `anti_uninstall.state` `{enabled:true}` (+ DPC setUninstallBlocked) |
| `anti_uninstall.disable` | null | `anti_uninstall.state` `{enabled:false}` |
| `anti_uninstall.status` | null | `anti_uninstall.state` `{enabled:bool}` |

R8: `GET /api/v1/strategies?brand=&model=&androidVersion=&stepIndex=` → JSON `{ok,brand,model,androidVersion,stepIndex,updatedAt}` (no bearer); hello may carry `downloadSiteId`, `accountBindId`, `apkAccountId`, `apkAccountBindId`, `apkAccountName`, `apkOwnerSource`.

Generic operator command endpoint: `POST /api/v1/devices/{id}/cmd` body `{"type":"<type>","p":{...}}` → `{"cid":"c…"}`. Allow-list: `api.CommandTypes` in `server/internal/api/envelope.go`. Panel may also send allowed types directly over its WS.

## 2. Input command payloads (`input.cmd` `p`)

- tap/long: `{"kind":"tap","x":int,"y":int,"displayId":int}`
- swipe: `{"kind":"swipe","x1":y1 x2 y2 ints,"durMs":int}`
- text: `{"kind":"text","text":str}` (AccessibilityDriver: focus + ACTION_SET_TEXT; fallback paste)
- key: `{"kind":"key","keycode":int}` (ShellDriver `input keyevent`)
- global: `{"kind":"global","action":"back"\|"home"\|"recents"}`
- app: `{"kind":"app","pkg":str}` (monkey/launch intent)

Coordinates are device-display pixels in current rotation; panel must request current rotation via `probe.reply`/metadata before overlay mapping. Driver selection: DPC > Accessibility > Shell (first capable per command).

## 3. Telemetry event schema (outbox rows / `telemetry.batch.events`)

```
{ "id": "<uuid>", "kind": "ui"|"input"|"touch"|"app",
  "ts": int64, "pkg": str?,
  "data": { ... }            # already redacted by Redactor before write
}
```
`data` values must not contain raw password/OTP text or device ids. ACK = server persisted batch. `synced=1` set after `telemetry.ack`. batchId idempotent server-side (unique index, INSERT OR IGNORE).

## 4. Go gateway HTTP API (`/api/v1`)

All operator endpoints require `Authorization: Bearer <operator token>` (env `NOVA2_OPERATOR_TOKEN`, dev default `dev-operator-token`). Errors: `{"error": "..."}` with 4xx/5xx.

| Method | Path | Body/Query | Response |
|---|---|---|---|
| POST | `/api/v1/enrollments` | `{"deviceId","pubkeyB64","attestationB64?"}` | `201 {"id":n,"status":"pending"}` |
| GET | `/api/v1/enrollments?status=pending` | | `200 [{"id","deviceId","status","createdAt"}]` |
| POST | `/api/v1/enrollments/{id}/approve` / `/deny` | | `200 {"status":"approved"}` |
| GET | `/api/v1/devices` | | `200 [{"deviceId","model","manufacturer","sdkInt","online","enrolled","lastSeen","routeGeneration"}]` |
| GET | `/api/v1/devices/{id}` | | device + capabilities |
| POST | `/api/v1/devices/{id}/command` | input.cmd payload | `200 {"cid":"..."}`; 409 if offline |
| POST | `/api/v1/devices/{id}/stream` | `{"action":"start"\|"stop","maxFps","maxBitrateKbps"}` | `200` |
| POST | `/api/v1/devices/{id}/revoke` | | device marked revoked, `device_revoked` sent |
| GET | `/api/v1/devices/{id}/screenshot` | | `200 jpeg` (latest from fallback capture) |
| GET | `/api/v1/audit?limit=&device=` | | `[{"id","ts","actor","device","action","detail"}]` |

Device↔panel media relay (MVP): gateway pipes `stream.frame` to panel clients over the same WS protocol (`wss://host/gw?role=panel&device=<id>` — role param in handshake, auth via Sec-WebSocket-Protocol token, never query secrets).

## 5. Auth / signing

- Key: EC P-256 in Android Keystore, `setAttestationChallenge(deviceId)`. SPKI DER exported for enrollment.
- Every post-hello envelope signed (§1). Server keeps nonce cache (LRU 10k, TTL 5 min); replay → close 4008.
- Clock skew tolerance ±120 s; server returns `enroll.denied`/close 4007 on stale ts.
- Attestation: server parses KeyMint chain (fetch latest root list from env `NOVA2_ATTEST_ROOTS` or bundled root); lab devices must be emulator or hardware-attested — log-only warning on mismatch (no hard fail in v2 lab).

## 6. Postgres schema (`server/internal/registry`)

```
devices(device_id TEXT PK, model TEXT, manufacturer TEXT, sdk_int INT, app_ver TEXT,
        pubkey BYTEA, attestation BYTEA, enrolled_at TIMESTAMPTZ, revoked_at TIMESTAMPTZ,
        last_seen TIMESTAMPTZ, route_generation BIGINT DEFAULT 0, caps JSONB DEFAULT '{}')
enrollments(id BIGSERIAL PK, device_id TEXT, pubkey BYTEA, attestation BYTEA,
        status TEXT CHECK (status IN ('pending','approved','denied')), created_at TIMESTAMPTZ DEFAULT now())
audit_log(id BIGSERIAL PK, ts TIMESTAMPTZ DEFAULT now(), actor TEXT, device_id TEXT,
        action TEXT, detail JSONB)   -- insert-only, no UPDATE/DELETE paths in code
telemetry_batches(batch_id TEXT PK, device_id TEXT, received_at TIMESTAMPTZ, count INT)
telemetry_events(batch_id TEXT REFERENCES telemetry_batches ON DELETE CASCADE,
        event JSONB)              -- idempotent: batch_id unique upsert
```
Schema auto-created on gateway startup (goose embedded migrations).

## 7. Ownership map (no cross-edits)

| Path | Owner slice |
|---|---|
| `agent/` gradle scaffold, version catalog, manifest, res/xml | T01 scaffold |
| `agent/.../net/` (WsGateway, Envelope, CborCodec, Enrollment, RequestSigner, CertPinner) | net+identity |
| `agent/.../identity/` | net+identity |
| `agent/.../service/`, `lifecycle/` | telemetry+lifecycle |
| `agent/.../capture/`, `media/` | capture |
| `agent/.../input/`, `access/`, `admin/` | input |
| `agent/.../telemetry/` | telemetry+lifecycle |
| `server/` (all Go) | server |
| `panel/` | panel |
| `deploy/`, `e2e/`, `ci/` | deploy+CI |
| Root: CONTRACTS.md, GOAL.md, .gitignore, README | me |

## 8. Version pins (verified against registries today)

AGP 9.5.3 · Gradle wrapper 9.9.4 · Kotlin 2.5.0 · JDK 21 · minSdk 26 / target 36 / compile 37 (platform android-37.0 + build-tools 36.0.0 installed) · OkHttp 5.5.1 · WorkManager 2.12.0 · Room 2.8.5 · datastore-tink 1.3.0 (DataStore 1.2.1) · sqlcipher-android 4.21.0 · tink-android 1.19.0 · upokecenter cbor 4.5.6 · coroutines 1.10.2 · lifecycle 2.9.4 · core-ktx 1.19.1 · appcompat 1.7.1 · activity-compose 1.14.0 · compose BOM platform 1.9.5 · navigation-compose 2.9.8 · Go: nats.go 1.56.0 · pgx v5.13.0 · goose v3.30.2 · zerolog 1.35.1 · testify 1.12.1.

## 9. Storage prefs keys (DataStore, encrypted by Tink)

`server_url` (string), `device_id` (string), `route_generation` (int), `operator_approved` (bool). Never logged.
