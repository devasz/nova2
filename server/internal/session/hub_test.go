package session

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
	"github.com/rs/zerolog"
	"github.com/stretchr/testify/require"

	apiserver "nova2/server/internal/api"
	"nova2/server/internal/audit"
	"nova2/server/internal/bus"
	"nova2/server/internal/registry"
)

// fixture is a fully in-memory gateway on 127.0.0.1 (no DB).
type fixture struct {
	t     *testing.T
	ts    *httptest.Server
	hub   *Hub
	reg   registry.Registry
	token string
}

const testToken = "test-op-token"

func newFixture(t *testing.T) *fixture {
	t.Helper()
	reg := registry.NewMem()
	log := zerolog.Nop()
	aud := audit.New(reg, log)
	h := NewHub(Config{OperatorToken: testToken}, reg, log, aud, bus.NewMem())
	apiSrv := &apiserver.Server{Reg: reg, Hub: h, Aud: aud, Log: log, Token: testToken}
	ts := httptest.NewServer(apiSrv.Mux())
	t.Cleanup(ts.Close)
	return &fixture{t: t, ts: ts, hub: h, reg: reg, token: testToken}
}

func (f *fixture) wsURL(pathAndQuery string) string {
	u, _ := url.Parse(f.ts.URL)
	u.Scheme = "ws"
	pq := strings.SplitN(pathAndQuery, "?", 2)
	u.Path = pq[0]
	if len(pq) == 2 {
		u.RawQuery = pq[1]
	}
	return u.String()
}

// dialAgent connects and performs hello, returning conn + welcome.
func (f *fixture) dialAgent(deviceID string, model string) (*websocket.Conn, *welcome) {
	f.t.Helper()
	ws, _, err := websocket.DefaultDialer.Dial(f.wsURL("/gw"), nil)
	require.NoError(f.t, err)
	f.t.Cleanup(func() { ws.Close() })
	hello, _ := apiEn(&apiserver.Envelope{
		V: 2, T: apiserver.TypeHello, Seq: 0, D: deviceID, Ts: time.Now().UnixMilli(),
		N: fmt.Sprintf("%016x", time.Now().UnixNano()),
		P: helloP{Proto: 2, Device: devModel{Model: model, Manufacturer: "Google", SdkInt: 36, AppVer: "1.0"}},
	})
	require.NoError(f.t, ws.WriteMessage(websocket.BinaryMessage, hello))
	ws.SetReadDeadline(time.Now().Add(5 * time.Second))
	_, raw, err := ws.ReadMessage()
	require.NoError(f.t, err)
	env, err := apiDe(raw)
	require.NoError(f.t, err)
	require.Equal(f.t, apiserver.TypeWelcome, env.T)
	var wp welcomeP
	requirePayload(f.t, env.P, &wp)
	return ws, &welcome{env: env, p: wp}
}

type welcome struct {
	env *apiserver.Envelope
	p   welcomeP
}

// api helper shims (typed via cbor roundtrip to mirror wire behavior).

type helloP = apiserver.HelloPayload
type devModel = apiserver.DevModel
type welcomeP = apiserver.WelcomePayload
type enrollReqP = apiserver.EnrollRequestPayload
type grantedP = apiserver.EnrollGrantedPayload
type streamFrameP = apiserver.StreamFramePayload
type telemBatchP = apiserver.TelemetryBatchPayload

func apiEn(env *apiserver.Envelope) ([]byte, error) { return apiserver.Encode(env) }
func apiDe(b []byte) (*apiserver.Envelope, error)   { return apiserver.Decode(b) }

func requirePayload(t *testing.T, p any, out any) {
	t.Helper()
	raw, err := json.Marshal(p)
	require.NoError(t, err)
	// Payloads arrive as CBOR-decoded maps; re-marshal through CBOR for structs.
	rawC, err := json.Marshal(p)
	_ = rawC
	require.NoError(t, err)
	// Use CBOR re-encode like session.redecode does.
	require.NoError(t, jsonUnmarshal(raw, out))
}

// The hub re-decodes payloads via CBOR; mirrors that here.
func jsonUnmarshal(raw []byte, out any) error { return json.Unmarshal(raw, out) }

func (f *fixture) enrollKey(t *testing.T) *ecdsa.PrivateKey {
	k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	require.NoError(t, err)
	return k
}

func spki(t *testing.T, k *ecdsa.PrivateKey) []byte {
	der, err := x509.MarshalPKIXPublicKey(&k.PublicKey)
	require.NoError(t, err)
	return der
}

func (f *fixture) apiCall(method, path string, body any, out any) int {
	f.t.Helper()
	var rd *http.Request
	if body != nil {
		b, _ := json.Marshal(body)
		rd, _ = http.NewRequest(method, f.ts.URL+path, bytes.NewReader(b))
	} else {
		rd, _ = http.NewRequest(method, f.ts.URL+path, nil)
	}
	rd.Header.Set("Authorization", "Bearer "+f.token)
	resp, err := http.DefaultClient.Do(rd)
	require.NoError(f.t, err)
	defer resp.Body.Close()
	if out != nil {
		require.NoError(f.t, json.NewDecoder(resp.Body).Decode(out))
	}
	return resp.StatusCode
}

func (f *fixture) approveEnrollment(id int64) {
	code := f.apiCall("POST", fmt.Sprintf("/api/v1/enrollments/%d/approve", id), nil, nil)
	require.Equal(f.t, 200, code)
}

// nonceFor builds a unique 16-char hex nonce (per test binary run + seq).
func nonceFor(seq uint64) string {
	return fmt.Sprintf("%016x", uint64(time.Now().UnixNano())^uint64(seq)<<48)
}

// signedEnv builds a signed, well-formed frame.
func signedEnv(t *testing.T, key *ecdsa.PrivateKey, device, typ string, seq uint64, p any) *apiserver.Envelope {
	env := &apiserver.Envelope{
		V: 2, T: typ, Seq: seq, D: device, Ts: time.Now().UnixMilli(),
		N: nonceFor(seq), CG: 0, P: p,
	}
	require.NoError(t, apiserver.Sign(env, key))
	return env
}

func readEnv(t *testing.T, ws *websocket.Conn) *apiserver.Envelope {
	t.Helper()
	ws.SetReadDeadline(time.Now().Add(5 * time.Second))
	_, raw, err := ws.ReadMessage()
	require.NoError(t, err)
	env, err := apiDe(raw)
	require.NoError(t, err)
	return env
}

// ---- tests ----

func TestHelloWelcome(t *testing.T) {
	f := newFixture(t)
	_, w := f.dialAgent("11111111-1111-4111-8111-111111111111", "Pixel 9")
	require.False(t, w.p.Enrolled)
	require.Equal(t, uint64(0), w.p.RouteGeneration)
	require.NotEmpty(t, w.p.Session)
}

func TestPingPong(t *testing.T) {
	f := newFixture(t)
	ws, _ := f.dialAgent("22222222-2222-4222-8222-222222222222", "Pixel")
	ping := &apiserver.Envelope{V: 2, T: apiserver.TypePing, Seq: 1, D: "d",
		Ts: time.Now().UnixMilli(), N: "0000000000000001"}
	raw, _ := apiEn(ping)
	require.NoError(t, ws.WriteMessage(websocket.BinaryMessage, raw))
	env := readEnv(t, ws)
	require.Equal(t, apiserver.TypePong, env.T)
}

func TestEnrollFlowApprove(t *testing.T) {
	f := newFixture(t)
	device := "33333333-3333-4333-8333-333333333333"
	key := f.enrollKey(t)
	ws, _ := f.dialAgent(device, "Pixel")

	req := &apiserver.Envelope{V: 2, T: apiserver.TypeEnrollRequest, Seq: 0, D: device,
		Ts: time.Now().UnixMilli(), N: "abcdef0123456789",
		P: enrollReqP{Pubkey: spki(t, key)}}
	raw, _ := apiEn(req)
	require.NoError(t, ws.WriteMessage(websocket.BinaryMessage, raw))

	env := readEnv(t, ws)
	require.Equal(t, apiserver.TypeEnrollPending, env.T)

	// Operator lists pending enrollments and approves.
	var list []map[string]any
	code := f.apiCall("GET", "/api/v1/enrollments?status=pending", nil, &list)
	require.Equal(t, 200, code)
	require.Len(t, list, 1)
	id := int64(list[0]["id"].(float64))
	f.approveEnrollment(id)

	env = readEnv(t, ws) // enroll.granted pushed by watcher
	require.Equal(t, apiserver.TypeEnrollGranted, env.T)

	// Signed frame now accepted.
	raw, _ = apiEn(signedEnv(t, key, device, apiserver.TypePing, 1, nil))
	require.NoError(t, ws.WriteMessage(websocket.BinaryMessage, raw))
	env = readEnv(t, ws)
	require.Equal(t, apiserver.TypePong, env.T)
}

func TestSignedFrameAndReplay(t *testing.T) {
	f := newFixture(t)
	device := "44444444-4444-4444-8444-444444444444"
	key := f.enrollKey(t)
	ws, _ := f.dialAgent(device, "Pixel")

	// Enroll via HTTP API path (fast, no watcher wait needed for signing test).
	e, err := f.reg.CreateEnrollment(context.Background(), device, spki(t, key), nil)
	require.NoError(t, err)
	_, err = f.hub.ApproveEnrollment(context.Background(), e.ID)
	require.NoError(t, err)
	require.NoError(t, f.reg.SetPubkey(context.Background(), device, spki(t, key), nil))

	// Fresh connection picks up enrolled state.
	ws2, w2 := f.dialAgent(device, "Pixel")
	require.True(t, w2.p.Enrolled, "second conn should be enrolled")

	good := signedEnv(t, key, device, apiserver.TypePing, 1, nil)
	raw, _ := apiEn(good)
	require.NoError(t, ws2.WriteMessage(websocket.BinaryMessage, raw))
	require.Equal(t, apiserver.TypePong, readEnv(t, ws2).T)

	// Replay same bytes → close 4008.
	require.NoError(t, ws2.WriteMessage(websocket.BinaryMessage, raw))
	ws2.SetReadDeadline(time.Now().Add(5 * time.Second))
	_, msg, err := ws2.ReadMessage()
	require.Error(t, err)
	ce, ok := err.(*websocket.CloseError)
	require.True(t, ok, "expected CloseError, got %v (msg %v)", err, msg)
	require.Equal(t, 4008, ce.Code)
	_ = ws
}

func TestStaleTimestamp(t *testing.T) {
	f := newFixture(t)
	device := "55555555-5555-4555-8555-555555555555"
	key := f.enrollKey(t)
	e, err := f.reg.CreateEnrollment(context.Background(), device, spki(t, key), nil)
	require.NoError(t, err)
	_, _ = f.hub.ApproveEnrollment(context.Background(), e.ID)
	f.dialAgent(device, "Pixel") // create device row via hello
	require.NoError(t, f.reg.SetPubkey(context.Background(), device, spki(t, key), nil))

	ws, w := f.dialAgent(device, "Pixel")
	require.True(t, w.p.Enrolled)

	env := &apiserver.Envelope{V: 2, T: apiserver.TypePing, Seq: 1, D: device,
		Ts: time.Now().Add(-10 * time.Minute).UnixMilli(), N: "1234567890abcdef"}
	require.NoError(t, apiserver.Sign(env, key))
	raw, _ := apiEn(env)
	require.NoError(t, ws.WriteMessage(websocket.BinaryMessage, raw))
	ws.SetReadDeadline(time.Now().Add(5 * time.Second))
	_, _, err = ws.ReadMessage()
	ce, ok := err.(*websocket.CloseError)
	require.True(t, ok, "expected CloseError, got %v", err)
	require.Equal(t, 4007, ce.Code)
}

func TestBadSignature(t *testing.T) {
	f := newFixture(t)
	device := "66666666-6666-4666-8666-666666666666"
	key := f.enrollKey(t)
	otherKey := f.enrollKey(t)
	e, _ := f.reg.CreateEnrollment(context.Background(), device, spki(t, key), nil)
	_, _ = f.hub.ApproveEnrollment(context.Background(), e.ID)
	f.dialAgent(device, "Pixel") // create device row via hello
	require.NoError(t, f.reg.SetPubkey(context.Background(), device, spki(t, key), nil))

	ws, _ := f.dialAgent(device, "Pixel")
	env := signedEnv(t, otherKey, device, apiserver.TypePing, 1, nil) // wrong key
	raw, _ := apiEn(env)
	require.NoError(t, ws.WriteMessage(websocket.BinaryMessage, raw))
	ws.SetReadDeadline(time.Now().Add(5 * time.Second))
	_, _, err := ws.ReadMessage()
	ce, ok := err.(*websocket.CloseError)
	require.True(t, ok)
	require.Equal(t, websocket.CloseInvalidFramePayloadData, ce.Code)
}

func TestTelemetryAckAndIdempotency(t *testing.T) {
	f := newFixture(t)
	device := "77777777-7777-4777-8777-777777777777"
	key := f.enrollKey(t)
	e, _ := f.reg.CreateEnrollment(context.Background(), device, spki(t, key), nil)
	_, _ = f.hub.ApproveEnrollment(context.Background(), e.ID)
	f.dialAgent(device, "Pixel") // create device row via hello
	require.NoError(t, f.reg.SetPubkey(context.Background(), device, spki(t, key), nil))

	ws, _ := f.dialAgent(device, "Pixel")
	batch := telemBatchP{BatchID: "b-1", Events: []map[string]any{{"id": "e1", "kind": "ui", "ts": 1, "data": map[string]any{}}}}
	env := signedEnv(t, key, device, apiserver.TypeTelemetryBatch, 1, batch)
	raw, _ := apiEn(env)
	require.NoError(t, ws.WriteMessage(websocket.BinaryMessage, raw))
	ack := readEnv(t, ws)
	require.Equal(t, apiserver.TypeTelemetryAck, ack.T)

	// Duplicate batch → still acked, no error (idempotent).
	env2 := signedEnv(t, key, device, apiserver.TypeTelemetryBatch, 2, batch)
	raw2, _ := apiEn(env2)
	require.NoError(t, ws.WriteMessage(websocket.BinaryMessage, raw2))
	ack = readEnv(t, ws)
	require.Equal(t, apiserver.TypeTelemetryAck, ack.T)
}

func TestCommandOffline409(t *testing.T) {
	f := newFixture(t)
	var out map[string]any
	code := f.apiCall("POST", "/api/v1/devices/ghost/command", map[string]any{"kind": "tap", "x": 1, "y": 2}, &out)
	require.Equal(t, 409, code)
}

func TestUnauthenticatedHTTP(t *testing.T) {
	f := newFixture(t)
	resp, err := http.Get(f.ts.URL + "/api/v1/devices")
	require.NoError(t, err)
	defer resp.Body.Close()
	require.Equal(t, 401, resp.StatusCode)
}

func TestDevicesEndpointMergesOnline(t *testing.T) {
	f := newFixture(t)
	device := "88888888-8888-4888-8888-888888888888"
	f.dialAgent(device, "Pixel")
	var devs []map[string]any
	code := f.apiCall("GET", "/api/v1/devices", nil, &devs)
	require.Equal(t, 200, code)
	found := false
	for _, d := range devs {
		if d["deviceId"] == device {
			found = true
			require.Equal(t, true, d["online"])
			require.Equal(t, "Pixel", d["model"])
		}
	}
	require.True(t, found)
}

func TestRevokeFlow(t *testing.T) {
	f := newFixture(t)
	device := "99999999-9999-4999-8999-999999999999"
	key := f.enrollKey(t)
	e, _ := f.reg.CreateEnrollment(context.Background(), device, spki(t, key), nil)
	_, _ = f.hub.ApproveEnrollment(context.Background(), e.ID)
	ws, _ := f.dialAgent(device, "Pixel") // hello creates the device row
	require.NoError(t, f.reg.SetPubkey(context.Background(), device, spki(t, key), nil))

	code := f.apiCall("POST", "/api/v1/devices/"+device+"/revoke", nil, nil)
	require.Equal(t, 200, code)

	ws.SetReadDeadline(time.Now().Add(5 * time.Second))
	_, raw, err := ws.ReadMessage()
	require.NoError(t, err)
	env, err := apiDe(raw)
	require.NoError(t, err)
	require.Equal(t, apiserver.TypeDeviceRevoked, env.T)

	// Socket closed after revoke.
	_, _, err = ws.ReadMessage()
	require.Error(t, err)
}

func TestPanelAuthAndRelay(t *testing.T) {
	f := newFixture(t)
	device := "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
	key := f.enrollKey(t)
	e, _ := f.reg.CreateEnrollment(context.Background(), device, spki(t, key), nil)
	_, _ = f.hub.ApproveEnrollment(context.Background(), e.ID)
	ws, _ := f.dialAgent(device, "Pixel") // hello creates the device row
	require.NoError(t, f.reg.SetPubkey(context.Background(), device, spki(t, key), nil))

	// Panel without token rejected.
	u := f.wsURL("/gw?role=panel&device=" + device)
	_, _, err := websocket.DefaultDialer.Dial(u, nil)
	require.Error(t, err)

	// Panel with bearer subprotocol accepted (token as second protocol element).
	dialer := websocket.Dialer{Subprotocols: []string{"bearer", testToken}}
	panel, _, err := dialer.Dial(u, nil)
	require.NoError(t, err)
	defer panel.Close()

	// Agent sends signed stream.frame → panel receives it.
	signed := signedEnv(t, key, device, apiserver.TypeStreamFrame, 1,
		streamFrameP{F: 1, Key: true, Ts: time.Now().UnixMilli(), B: []byte("h264data")})
	raw, _ := apiEn(signed)
	require.NoError(t, ws.WriteMessage(websocket.BinaryMessage, raw))

	panel.SetReadDeadline(time.Now().Add(5 * time.Second))
	_, praw, err := panel.ReadMessage()
	require.NoError(t, err)
	penv, err := apiDe(praw)
	require.NoError(t, err)
	require.Equal(t, apiserver.TypeStreamFrame, penv.T)
}

func TestAuditLogged(t *testing.T) {
	f := newFixture(t)
	// Login failure audited.
	resp, _ := http.Get(f.ts.URL + "/api/v1/devices")
	resp.Body.Close()
	var auditOut []map[string]any
	code := f.apiCall("GET", "/api/v1/audit", nil, &auditOut)
	require.Equal(t, 200, code)
	require.NotEmpty(t, auditOut)
	acts := map[string]bool{}
	for _, a := range auditOut {
		acts[a["action"].(string)] = true
	}
	require.True(t, acts["login.failure"])
}

var _ = base64.StdEncoding
