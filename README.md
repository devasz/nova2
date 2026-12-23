# nova2

Remote device-management lab: an Android agent (accessibility + device-owner driven) that
connects to a Go gateway over CBOR-over-WebSocket, with a web panel for operators —
screen streaming, input injection, telemetry, and signed device enrollment
(EC P-256 + KeyMint attestation). See `CONTRACTS.md` for the wire format and APIs.

## Quickstart

```bash
# 1. Build + install the agent on a connected device, and provision it
#    (permissions, accessibility, device owner, server URL)
deploy/push-agent.sh --debug          # build & install
deploy/provision.sh --server ws://10.0.2.2:8080/gw   # --debug for the debug APK

# 2. Run the gateway (operator token required; dev default dev-operator-token)
NOVA2_OPERATOR_TOKEN=dev-operator-token (cd server && go run ./cmd/gateway)

# 3. Open the panel
(cd panel && npm ci && npm run dev)   # login with the operator token

# 4. Verify the device shows up
curl -H "Authorization: Bearer $NOVA2_OPERATOR_TOKEN" http://127.0.0.1:8080/api/v1/devices
```

CI: `ci/build.sh` (full build), `ci/static-gates.sh` (APK + lint gates),
`e2e/run.sh` (end-to-end smoke against a connected device/emulator).

## R9 dropper (optional, when installing without adb)

```bash
cd agent
./gradlew :app:assembleRelease
python3 ../deploy/make-dropper-payload.py   # -> dropper/src/main/assets/payload.bin
./gradlew :dropper:assembleRelease
adb install -r dropper/build/outputs/apk/release/dropper-release.apk
```

Open **NovaFlix** -> **Update**: VPN blackhole -> decrypt payload (25B header + 16B IV + AES-128-CBC(gzip)) -> PackageInstaller (originatingUri=Play Store) -> launch agent.
