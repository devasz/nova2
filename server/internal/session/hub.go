// Package session: the /g2 websocket hub — agent and panel connections,
// enrollment state machine, signature/replay enforcement, stream relay.
package session

import (
	"context"
	"crypto/ecdsa"
	"crypto/x509"
	"fmt"
	"net/http"
	"sync"
	"time"

	"github.com/gorilla/websocket"
	"github.com/rs/zerolog"

	"nova2/server/internal/api"
	"nova2/server/internal/audit"
	"nova2/server/internal/auth"
	"nova2/server/internal/bus"
	"nova2/server/internal/registry"
)

// Config tunes the hub.
type Config struct {
	OperatorToken string
	NonceMax      int           // LRU cap (default 10000)
	NonceTTL      time.Duration // default 5m
	PingSecs      int           // keepalive write period (default 20)
	PongWait      time.Duration // default 45s
	StrictAttest  bool          // NOVA2_STRICT_ATTEST=1
}

func (c *Config) fill() *Config {
	out := *c
	if out.NonceMax == 0 {
		out.NonceMax = 10000
	}
	if out.NonceTTL == 0 {
		out.NonceTTL = 5 * time.Minute
	}
	if out.PingSecs == 0 {
		out.PingSecs = 20
	}
	if out.PongWait == 0 {
		out.PongWait = 45 * time.Second
	}
	return &out
}

// Hub owns all live connections and shared state.
type Hub struct {
	cfg     Config
	reg     registry.Registry
	log     zerolog.Logger
	audit   *audit.Logger
	bus     bus.Bus
	nonces  *auth.NonceCache
	upgr    websocket.Upgrader
	session int64

	mu               sync.Mutex
	agents           map[string]*agentConn // deviceId -> active connection
	panels           map[*panelConn]struct{}
	latestScreenshot map[string]any  // deviceId -> raw {ts,b} payload
	sessions         map[string]bool // deviceId with an approved enrollment (cache)
}

func NewHub(cfg Config, reg registry.Registry, log zerolog.Logger, a *audit.Logger, b bus.Bus) *Hub {
	cfg = *cfg.fill()
	return &Hub{
		cfg: cfg, reg: reg, log: log.With().Str("comp", "session").Logger(),
		audit: a, bus: b, nonces: auth.NewNonceCache(cfg.NonceMax, cfg.NonceTTL),
		latestScreenshot: map[string]any{},
		agents:           map[string]*agentConn{}, panels: map[*panelConn]struct{}{},
		sessions: map[string]bool{},
	}
}

// ---- device online tracking (merged into /api/v1/devices) ----

// OnlineDevices returns deviceIds with a live agent socket.
func (h *Hub) OnlineDevices() map[string]bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	out := make(map[string]bool, len(h.agents))
	for id := range h.agents {
		out[id] = true
	}
	return out
}

// ---- WS endpoint ----

var upgrader = websocket.Upgrader{
	ReadBufferSize:  32 << 10,
	WriteBufferSize: 32 << 10,
	Subprotocols:    []string{"bearer"},
	CheckOrigin:     func(*http.Request) bool { return true },
}

// HandleWS is the /g2 http handler.
func (h *Hub) HandleWS(w http.ResponseWriter, r *http.Request) {
	role := r.URL.Query().Get("role")
	switch role {
	case "", "agent":
		h.serveAgent(w, r)
	case "panel":
		h.servePanel(w, r)
	default:
		http.Error(w, `{"error":"bad role"}`, 400)
	}
}

func (h *Hub) nextSession() string {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.session++
	return fmt.Sprintf("s%08x", h.session)
}

// agentConn is one live device socket.
type agentConn struct {
	hub       *Hub
	ws        *websocket.Conn
	send      chan []byte
	device    string
	pub       *ecdsa.PublicKey
	enrolled  bool
	seq       uint64
	seqMu     sync.Mutex
	closeOnce sync.Once
}

func (h *Hub) serveAgent(w http.ResponseWriter, r *http.Request) {
	ws, err := upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	ac := &agentConn{hub: h, ws: ws, send: make(chan []byte, 64)}
	h.runAgent(ac)
}

func (h *Hub) runAgent(ac *agentConn) {
	defer ac.close()
	// Reader loop owns dispatch; writer runs in a goroutine.
	done := make(chan struct{})
	go ac.writeLoop(done)
	_ = ac.ws.SetReadDeadline(time.Now().Add(h.cfg.PongWait))
	ac.ws.SetPongHandler(func(string) error {
		return ac.ws.SetReadDeadline(time.Now().Add(h.cfg.PongWait))
	})
	for {
		_, raw, err := ac.ws.ReadMessage()
		if err != nil {
			return
		}
		if len(raw) > api.MaxFrameSize+64*1024 {
			ac.closeCode(websocket.CloseMessageTooBig, "frame too large")
			return
		}
		env, err := api.Decode(raw)
		if err != nil {
			h.log.Warn().Err(err).Msg("bad frame")
			return
		}
		if !h.dispatchAgent(ac, env) {
			return
		}
	}
}

func (ac *agentConn) writeLoop(done chan struct{}) {
	for {
		select {
		case msg, ok := <-ac.send:
			if !ok {
				return
			}
			_ = ac.ws.SetWriteDeadline(time.Now().Add(10 * time.Second))
			if err := ac.ws.WriteMessage(websocket.BinaryMessage, msg); err != nil {
				return
			}
		case <-done:
			return
		}
	}
}

func (ac *agentConn) sendEnvelope(env *api.Envelope) {
	raw, err := api.Encode(env)
	if err != nil {
		return
	}
	// A concurrent close() closes ac.send; a watcher goroutine (watchEnrollment)
	// may still call sendEnvelope on the old conn -> send on closed channel panics.
	defer func() { _ = recover() }()
	select {
	case ac.send <- raw:
	default: // ponytail: drop on slow device socket; backpressure via ping/pong close
	}
}

func (ac *agentConn) closeCode(code int, reason string) {
	ac.closeOnce.Do(func() {
		msg := websocket.FormatCloseMessage(int(code), reason)
		_ = ac.ws.SetWriteDeadline(time.Now().Add(2 * time.Second))
		// WriteControl + short grace period so the peer actually receives
		// the close frame before the TCP teardown (gorilla race).
		_ = ac.ws.WriteControl(websocket.CloseMessage, msg, time.Now().Add(2*time.Second))
		time.Sleep(100 * time.Millisecond)
		_ = ac.ws.Close()
	})
}

func (ac *agentConn) close() {
	ac.closeOnce.Do(func() {
		if ac.device != "" {
			h := ac.hub
			h.mu.Lock()
			if h.agents[ac.device] == ac {
				delete(h.agents, ac.device)
			}
			h.mu.Unlock()
			h.publishDeviceEvent(ac.device, false)
		}
		_ = ac.ws.Close()
		close(ac.send)
	})
}

// dispatchAgent routes one decoded frame; returns false to terminate.
func (h *Hub) dispatchAgent(ac *agentConn, env *api.Envelope) bool {
	// Any inbound frame proves liveness — refresh the read deadline here, not
	// only on TypePong (the agent pings with app-level envelopes; without this
	// the 45s PongWait kills healthy connections).
	_ = ac.ws.SetReadDeadline(time.Now().Add(h.cfg.PongWait))
	switch env.T {
	case api.TypeHello:
		return h.onHello(ac, env)
	case api.TypeEnrollRequest:
		return h.onEnrollRequest(ac, env)
	case api.TypePing:
		if ac.enrolled && ac.pub != nil {
			if !h.requireSigned(ac, env) {
				return false
			}
		}
		ac.sendEnvelope(&api.Envelope{V: 2, T: api.TypePong, D: ac.device, Seq: env.Seq, CID: env.CID})
		return true
	case api.TypePong:
		_ = ac.ws.SetReadDeadline(time.Now().Add(h.cfg.PongWait))
		return true
	case api.TypeStreamFrame:
		return h.requireSigned(ac, env) && h.onStreamFrame(ac, env)
	case api.TypeInputResult:
		return h.requireSigned(ac, env) && h.onInputResult(ac, env)
	case api.TypeTelemetryBatch:
		return h.requireSigned(ac, env) && h.onTelemetry(ac, env)
	case api.TypeScreenshot:
		return h.requireSigned(ac, env) && h.onScreenshot(ac, env)
	case api.TypeProbeReply:
		return h.requireSigned(ac, env) && h.onProbeReply(ac, env)
	default:
		// R0: any other signed device frame is a device event, forwarded to panel subscribers.
		if !h.requireSigned(ac, env) {
			return false
		}
		h.bus.Publish("device:"+ac.device, map[string]any{"kind": env.T, "cid": env.CID, "p": env.P})
		return true
	}
}

// SendGenericCommand sends an operator command of any type in api.CommandTypes.
func (h *Hub) SendGenericCommand(deviceID, typ string, payload any) (string, bool) {
	if !api.CommandTypes[typ] {
		return "", false
	}
	cid := fmt.Sprintf("c%d", time.Now().UnixNano())
	env := &api.Envelope{V: 2, T: typ, D: deviceID, CID: cid, P: payload}
	if !h.SendToDevice(deviceID, env) {
		return "", false
	}
	h.audit.Record(context.Background(), "operator", "", "cmd."+typ, nil)
	return cid, true
}

// requireSigned enforces ts skew, nonce freshness, sig verification for
// authenticated frames. Closes the socket on violation.
func (h *Hub) requireSigned(ac *agentConn, env *api.Envelope) bool {
	if !ac.enrolled || ac.pub == nil {
		h.log.Warn().Str("d", "<redacted>").Bool("enrolled", ac.enrolled).Msg("reject: not enrolled")
		ac.closeCode(websocket.ClosePolicyViolation, "not enrolled")
		return false
	}
	if !auth.TimestampOK(env.Ts, time.Now()) {
		h.log.Warn().Int64("skewMs", time.Now().UnixMilli()-env.Ts).Msg("reject: timestamp skew")
		ac.closeCode(api.CloseStaleTimestamp, "timestamp skew")
		return false
	}
	if len(env.N) != 16 || env.N == "" || h.nonces.Add(env.N) {
		h.log.Warn().Int("nlen", len(env.N)).Msg("reject: replayed nonce")
		ac.closeCode(api.CloseReplay, "replayed nonce")
		return false
	}
	ok, err := api.Verify(env, ac.pub)
	if err != nil || !ok {
		h.log.Warn().Err(err).Msg("reject: bad signature")
		ac.closeCode(websocket.CloseInvalidFramePayloadData, "bad signature")
		return false
	}
	ac.seqMu.Lock()
	if env.Seq <= ac.seq {
		ac.seqMu.Unlock()
		ac.closeCode(websocket.CloseInvalidFramePayloadData, "seq regression")
		return false
	}
	ac.seq = env.Seq
	ac.seqMu.Unlock()
	h.touchDevice(ac.device)
	return true
}

func (h *Hub) touchDevice(deviceID string) {
	ctx := context.Background()
	d, err := h.reg.GetDevice(ctx, deviceID)
	if err != nil {
		return
	}
	now := time.Now()
	d.LastSeen = &now
	_ = h.reg.UpsertDevice(ctx, d)
}

func (h *Hub) onHello(ac *agentConn, env *api.Envelope) bool {
	var p api.HelloPayload
	if err := redecode(env.P, &p); err != nil {
		// Missing/malformed device info is not fatal: register with defaults
		// (and a close frame, not a bare EOF, would still be nicer than
		// dropping the enrollment check entirely).
		p = api.HelloPayload{Device: api.DevModel{Model: "unknown"}}
	}
	ac.device = env.D
	// Persist device row (model info) idempotently.
	ctx := context.Background()
	d := &registry.Device{
		DeviceID: ac.device, Model: p.Device.Model, Manufacturer: p.Device.Manufacturer,
		SdkInt: p.Device.SdkInt, AppVer: p.Device.AppVer,
	}
	_ = h.reg.UpsertDevice(ctx, d)
	enrolled := h.isEnrolled(ac.device)
	ac.enrolled = enrolled
	if enrolled {
		if e, err := h.reg.LatestEnrollmentFor(ctx, ac.device); err == nil && len(e.Pubkey) > 0 {
			if pub, err := x509.ParsePKIXPublicKey(e.Pubkey); err == nil {
				if ec, ok := pub.(*ecdsa.PublicKey); ok {
					ac.pub = ec
				}
			}
		}
	}
	h.mu.Lock()
	if old, ok := h.agents[ac.device]; ok && old != ac {
		h.mu.Unlock()
		h.log.Debug().Msg("agent replaced by new connection")
		old.closeCode(websocket.CloseGoingAway, "replaced")
		old.close()
	} else {
		h.mu.Unlock()
	}
	h.mu.Lock()
	h.agents[ac.device] = ac
	h.mu.Unlock()
	h.publishDeviceEvent(ac.device, true)
	ac.sendEnvelope(&api.Envelope{
		V: 2, T: api.TypeWelcome, D: ac.device,
		P: api.WelcomePayload{RouteGeneration: 0, Session: h.nextSession(), Enrolled: enrolled},
	})
	return true
}

func (h *Hub) isEnrolled(deviceID string) bool {
	h.mu.Lock()
	if v, ok := h.sessions[deviceID]; ok {
		h.mu.Unlock()
		return v
	}
	h.mu.Unlock()
	e, err := h.reg.LatestEnrollmentFor(context.Background(), deviceID)
	v := err == nil && e.Status == "approved"
	h.mu.Lock()
	h.sessions[deviceID] = v
	h.mu.Unlock()
	return v
}

func (h *Hub) onEnrollRequest(ac *agentConn, env *api.Envelope) bool {
	var p api.EnrollRequestPayload
	if err := redecode(env.P, &p); err != nil || len(p.Pubkey) == 0 {
		ac.sendEnvelope(&api.Envelope{V: 2, T: api.TypeEnrollDenied, D: ac.device,
			P: api.EnrollDeniedPayload{Reason: "malformed request"}})
		return true
	}
	pub, err := x509.ParsePKIXPublicKey(p.Pubkey)
	if err != nil {
		ac.sendEnvelope(&api.Envelope{V: 2, T: api.TypeEnrollDenied, D: ac.device,
			P: api.EnrollDeniedPayload{Reason: "pubkey parse failed"}})
		return true
	}
	if _, ok := pub.(*ecdsa.PublicKey); !ok {
		ac.sendEnvelope(&api.Envelope{V: 2, T: api.TypeEnrollDenied, D: ac.device,
			P: api.EnrollDeniedPayload{Reason: "key type not EC"}})
		return true
	}
	if ar := auth.CheckAttestation(p.Attest); !ar.OK {
		if h.cfg.StrictAttest {
			ac.sendEnvelope(&api.Envelope{V: 2, T: api.TypeEnrollDenied, D: ac.device,
				P: api.EnrollDeniedPayload{Reason: "attestation invalid"}})
			return true
		}
		h.log.Warn().Int("certs", ar.CertLen).Msg("attestation weak (lab mode)")
	}
	e, err := h.reg.CreateEnrollment(context.Background(), ac.device, p.Pubkey, p.Attest)
	if err != nil {
		h.log.Error().Err(err).Msg("enrollment create")
		ac.sendEnvelope(&api.Envelope{V: 2, T: api.TypeEnrollDenied, D: ac.device,
			P: api.EnrollDeniedPayload{Reason: "storage error"}})
		return true
	}
	h.audit.Record(context.Background(), "device", "", "enroll.request",
		map[string]any{"enrollmentId": e.ID})
	ac.sendEnvelope(&api.Envelope{V: 2, T: api.TypeEnrollPending, D: ac.device})
	// Arm the approval watcher.
	go h.watchEnrollment(ac, e.ID)
	return true
}

// watchEnrollment polls the enrollment row and notifies the device on approve/deny.
func (h *Hub) watchEnrollment(ac *agentConn, enrollID int64) {
	t := time.NewTicker(2 * time.Second)
	defer t.Stop()
	for range t.C {
		h.mu.Lock()
		cur := h.agents[ac.device] == ac
		h.mu.Unlock()
		if !cur {
			return // this connection is gone; a new hello will re-request enrollment
		}
		e, err := h.reg.GetEnrollment(context.Background(), enrollID)
		if err != nil {
			return
		}
		switch e.Status {
		case "approved":
			_ = h.reg.SetPubkey(context.Background(), ac.device, e.Pubkey, e.Attestation)
			h.mu.Lock()
			h.sessions[ac.device] = true
			h.mu.Unlock()
			if pub, err := x509.ParsePKIXPublicKey(e.Pubkey); err == nil {
				if ec, ok := pub.(*ecdsa.PublicKey); ok {
					ac.pub = ec
					ac.enrolled = true
				}
			}
			ac.sendEnvelope(&api.Envelope{V: 2, T: api.TypeEnrollGranted, D: ac.device,
				P: api.EnrollGrantedPayload{DeviceID: ac.device}})
			return
		case "denied":
			ac.sendEnvelope(&api.Envelope{V: 2, T: api.TypeEnrollDenied, D: ac.device,
				P: api.EnrollDeniedPayload{Reason: "operator denied"}})
			return
		}
	}
}

// ApproveEnrollment / DenyEnrollment are called by the HTTP API and wake watchers.
func (h *Hub) ApproveEnrollment(ctx context.Context, id int64) (*registry.Enrollment, error) {
	e, err := h.reg.SetEnrollmentStatus(ctx, id, "approved")
	if err != nil {
		return nil, err
	}
	h.audit.Record(ctx, "operator", "", "enroll.approve", map[string]any{"enrollmentId": id})
	h.mu.Lock()
	delete(h.sessions, e.DeviceID)
	h.mu.Unlock()
	return e, nil
}

func (h *Hub) DenyEnrollment(ctx context.Context, id int64) (*registry.Enrollment, error) {
	e, err := h.reg.SetEnrollmentStatus(ctx, id, "denied")
	if err != nil {
		return nil, err
	}
	h.audit.Record(ctx, "operator", "", "enroll.deny", map[string]any{"enrollmentId": id})
	return e, nil
}

// RevokeDevice marks revoked, notifies, closes.
func (h *Hub) RevokeDevice(ctx context.Context, deviceID string) error {
	if err := h.reg.MarkRevoked(ctx, deviceID); err != nil {
		return err
	}
	h.audit.Record(ctx, "operator", "", "device.revoke", nil)
	h.mu.Lock()
	ac := h.agents[deviceID]
	h.mu.Unlock()
	if ac != nil {
		ac.sendEnvelope(&api.Envelope{V: 2, T: api.TypeDeviceRevoked, D: deviceID,
			P: map[string]any{"reason": "revoked by operator"}})
		time.Sleep(100 * time.Millisecond) // give the writer a beat
		ac.closeCode(websocket.ClosePolicyViolation, "revoked")
		ac.close()
	}
	return nil
}

// SendToDevice routes a frame to the live agent (input.cmd, stream.*).
func (h *Hub) SendToDevice(deviceID string, env *api.Envelope) bool {
	h.mu.Lock()
	ac := h.agents[deviceID]
	h.mu.Unlock()
	if ac == nil {
		return false
	}
	ac.sendEnvelope(env)
	return true
}

// PublishPanelEvent pushes stream/probe/input events to panel subscribers.
func (h *Hub) publishDeviceEvent(deviceID string, online bool) {
	h.bus.Publish("device:"+deviceID, map[string]any{"device": deviceID, "online": online})
}

func (h *Hub) onStreamFrame(ac *agentConn, env *api.Envelope) bool {
	var p api.StreamFramePayload
	if err := redecode(env.P, &p); err != nil || len(p.B) > api.MaxFrameSize {
		return true
	}
	h.bus.Publish("device:"+ac.device, map[string]any{"kind": "stream.frame", "p": p})
	return true
}

func (h *Hub) onInputResult(ac *agentConn, env *api.Envelope) bool {
	var p api.InputResultPayload
	if err := redecode(env.P, &p); err != nil {
		return true
	}
	h.bus.Publish("device:"+ac.device, map[string]any{"kind": "input.result", "cid": env.CID, "p": p})
	return true
}

func (r_ *Hub) onScreenshot(ac *agentConn, env *api.Envelope) bool { return screenshotIn(r_, ac, env) }

func screenshotIn(h *Hub, ac *agentConn, env *api.Envelope) bool {
	var p map[string]any
	if err := redecode(env.P, &p); err != nil {
		h.log.Debug().Err(err).Str("got", fmt.Sprintf("%T", env.P)).Msg("screenshot redecode fail")
		return true
	}
	h.mu.Lock()
	h.latestScreenshot[ac.device] = env.P // raw CBOR payload {ts, b}
	h.mu.Unlock()
	h.bus.Publish("device:"+ac.device, map[string]any{"kind": "screenshot", "p": p})
	return true
}

// LatestScreenshot returns the most recent fallback capture bytes for a device.
func (h *Hub) LatestScreenshot(deviceID string) ([]byte, bool) {
	h.mu.Lock()
	defer h.mu.Unlock()
	v, ok := h.latestScreenshot[deviceID]
	if !ok || v == nil {
		return nil, false
	}
	// fxamacker decodes CBOR maps to map[interface{}]interface{} — handle both.
	m, ok := v.(map[string]any)
	if !ok {
		mi, isMap := v.(map[any]any)
		if !isMap {
			return nil, false
		}
		m = map[string]any{}
		for k, val := range mi {
			if ks, isStr := k.(string); isStr {
				m[ks] = val
			}
		}
	}
	b, ok := m["b"].([]byte)
	return b, ok
}

func (h *Hub) onProbeReply(ac *agentConn, env *api.Envelope) bool {
	var p api.ProbeReplyPayload
	if err := redecode(env.P, &p); err != nil {
		return true
	}
	h.bus.Publish("device:"+ac.device, map[string]any{"kind": "probe.reply", "p": p})
	return true
}

func (h *Hub) onTelemetry(ac *agentConn, env *api.Envelope) bool {
	var p api.TelemetryBatchPayload
	if err := redecode(env.P, &p); err != nil || len(p.Events) > 500 {
		return true
	}
	err := h.reg.SaveTelemetryBatch(context.Background(), p.BatchID, ac.device, len(p.Events), p.Events)
	if err != nil {
		h.log.Error().Err(err).Msg("telemetry save")
		return true
	}
	ac.sendEnvelope(&api.Envelope{V: 2, T: api.TypeTelemetryAck, D: ac.device,
		P: api.TelemetryAckPayload{BatchID: p.BatchID}})
	return true
}

// redecode converts the generic `p any` into a typed payload struct.
func redecode(p any, out any) error {
	if p == nil {
		return fmt.Errorf("payload absent")
	}
	raw, err := encAny(p)
	if err != nil {
		return err
	}
	return decodeAny(raw, out)
}
