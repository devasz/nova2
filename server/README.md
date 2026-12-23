# nova2 gateway server

Single Go binary: WS gateway (`/gw`) + operator HTTP API (`/api/v1`), per `CONTRACTS.md`.

## Run

```sh
# with Postgres (recommended):
docker compose -f server/docker-compose.yml up -d
cd server
NOVA2_DB="postgres://nova2:nova2@localhost:15432/nova2" go run ./cmd/gateway

# DB-less dev (in-memory registry, data lost on exit):
go run ./cmd/gateway
```

## Env

| Var | Default | Meaning |
|---|---|---|
| `NOVA2_LISTEN` | `:8080` | listen address |
| `NOVA2_DB` | _(empty → in-memory)_ | Postgres DSN (`postgres://user:pass@host/db`) |
| `NOVA2_OPERATOR_TOKEN` | `dev-operator-token` | bearer token for `/api/v1` and panel WS (`Sec-WebSocket-Protocol: bearer,<token>`) |
| `NOVA2_PING_SECS` | `20` | keepalive interval |
| `NOVA2_STRICT_ATTEST` | `0` | `1` = hard-fail enrollment on weak attestation (default lab mode: log-only) |

## Test

```sh
cd server
go test ./...                 # in-memory; DB-less, always runs
NOVA2_TEST_DB="postgres://nova2:nova2@localhost:15432/nova2?sslmode=disable" go test ./...   # adds Postgres roundtrip
go vet ./...
```

Postgres-dependent tests `t.Skip` when `NOVA2_TEST_DB` is unset or unreachable.

## Layout

- `cmd/gateway` — binary, env, graceful shutdown
- `internal/api` — CBOR envelope (§1) + `/api/v1` HTTP handlers (§4)
- `internal/session` — `/gw` hub: agent + panel connections, enrollment state machine, sig/replay enforcement, stream relay
- `internal/registry` — `Registry` interface; pgx v5 Postgres impl (schema §6 auto-applied) + in-memory impl for tests
- `internal/auth` — bearer middleware, nonce LRU cache (10k/5min → close 4008), ±120s ts skew (→ close 4007), KeyMint attestation structure check
- `internal/audit` — insert-only audit rows + query
- `internal/bus` — in-process pub/sub (NATS swap point)
