# nova2 Operator Panel

Vanilla-JS single-page operator panel. No build step, no npm dependencies — open
`index.html` behind any static server (e.g. `python3 -m http.server -d panel`)
with the gateway serving `/api/v1` and `/gw` on the same origin.

## Login

Enter the operator token (`NOVA2_OPERATOR_TOKEN`, dev default `dev-operator-token`).
It is stored in `sessionStorage` only — never localStorage — and sent as
`Authorization: Bearer <token>` plus WS subprotocol `bearer,<token>`.

## Views

- **Devices** — polls `GET /api/v1/devices` every 3s; click a row for detail.
- **Device detail** — live screen over `ws(s)://host/gw?role=panel&device=<id>`.
  Frames are binary CBOR envelopes; H.264 decoded via WebCodecs when the browser
  supports it, otherwise a 1/s polled JPEG screenshot (`GET .../screenshot`).
  Canvas input: tap / swipe (drag), text box, Back/Home/Recents, launch-app.
  Start/Stop stream buttons POST `.../stream`.
- **Enrollments** — pending list, Approve/Deny, polls 5s.
- **Audit** — last 100 entries, polls 10s.

## Files

- `cbor.js` — minimal CBOR codec (RFC 8949 subset, no tags/indefinite).
- `screenview.js` — WebCodecs H.264 + screenshot-fallback rendering, coord scaling.
- `app.js` — views, polling, WS relay, input wiring.
- `test/panel.test.mjs` — pure-function tests: `node --test panel/test/`.
