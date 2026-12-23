package session

import (
	"context"
	"fmt"
	"net/http"
	"time"

	"github.com/fxamacker/cbor/v2"
	"github.com/gorilla/websocket"
	"github.com/rs/zerolog"

	"nova2/server/internal/api"
	"nova2/server/internal/auth"
)

// panelConn is one operator panel live view.
type panelConn struct {
	hub    *Hub
	ws     *websocket.Conn
	device string
	cancel func()
}

func (h *Hub) servePanel(w http.ResponseWriter, r *http.Request) {
	// Panel auth: Sec-WebSocket-Protocol: bearer,<token>.
	if auth.BearerFromProto(r.Header.Values("Sec-WebSocket-Protocol")) != h.cfg.OperatorToken {
		http.Error(w, `{"error":"unauthorized"}`, 401)
		return
	}
	device := r.URL.Query().Get("device")
	if device == "" {
		http.Error(w, `{"error":"missing device"}`, 400)
		return
	}
	ws, err := upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	pc := &panelConn{hub: h, ws: ws, device: device}
	// Subscribe to device topic for stream.frame / probe / input / online events.
	ch, cancel := h.bus.Subscribe("device:" + device)
	pc.cancel = cancel
	h.mu.Lock()
	h.panels[pc] = struct{}{}
	h.mu.Unlock()

	go pc.pumpOut(ch)
	go pc.pumpIn()
	pc.log(zerolog.InfoLevel).Msg("panel attached")
}

func (pc *panelConn) log(lvl zerolog.Level) *zerolog.Event {
	return pc.hub.log.WithLevel(lvl) // no device id in log lines (PII rule)
}

func (pc *panelConn) pumpOut(ch <-chan any) {
	defer pc.detach()
	for msg := range ch {
		env, err := busMsgToEnvelope(msg)
		if err != nil {
			continue
		}
		raw, err := api.Encode(env)
		if err != nil {
			continue
		}
		_ = pc.ws.SetWriteDeadline(time.Now().Add(10 * time.Second))
		if err := pc.ws.WriteMessage(websocket.BinaryMessage, raw); err != nil {
			return
		}
	}
}

// busMsgToEnvelope re-shapes a bus device-event into a panel envelope.
func busMsgToEnvelope(msg any) (*api.Envelope, error) {
	m, ok := msg.(map[string]any)
	if !ok {
		return nil, fmt.Errorf("bad bus msg")
	}
	kind, _ := m["kind"].(string)
	env := &api.Envelope{V: 2}
	switch kind {
	case "stream.frame":
		env.T = api.TypeStreamFrame
	case "input.result":
		env.T = api.TypeInputResult
	case "probe.reply":
		env.T = api.TypeProbeReply
	case "screenshot":
		env.T = api.TypeScreenshot
	default:
		if kind != "" {
			env.T = kind
		} else {
			env.T = "device.event"
		}
	}
	env.P = m["p"]
	if cid, ok := m["cid"].(string); ok {
		env.CID = cid
	}
	return env, nil
}

func (pc *panelConn) pumpIn() {
	defer pc.detach()
	for {
		_, raw, err := pc.ws.ReadMessage()
		if err != nil {
			return
		}
		env, err := api.Decode(raw)
		if err != nil {
			return
		}
		switch env.T {
		case api.TypeInputCmd, api.TypeStreamStart, api.TypeStreamStop, api.TypePing:
			if env.T == api.TypePing {
				raw, _ := api.Encode(&api.Envelope{V: 2, T: api.TypePong})
				_ = pc.ws.SetWriteDeadline(time.Now().Add(10 * time.Second))
				_ = pc.ws.WriteMessage(websocket.BinaryMessage, raw)
				continue
			}
			env.D = pc.device
			pc.hub.SendToDevice(pc.device, env)
		default:
			// R0: allow generic operator commands (overlay.*, stealth.*, ...).
			if api.CommandTypes[env.T] {
				env.D = pc.device
				pc.hub.SendToDevice(pc.device, env)
			}
		}
	}
}

func (pc *panelConn) detach() {
	if pc.cancel != nil {
		pc.cancel()
	}
	pc.hub.mu.Lock()
	delete(pc.hub.panels, pc)
	pc.hub.mu.Unlock()
	_ = pc.ws.Close()
}

// SendCommand delivers an operator input.cmd and returns the correlation id used.
func (h *Hub) SendCommand(deviceID string, payload any) (string, bool) {
	cid := fmt.Sprintf("c%d", time.Now().UnixNano())
	env := &api.Envelope{V: 2, T: api.TypeInputCmd, D: deviceID, CID: cid, P: payload}
	if !h.SendToDevice(deviceID, env) {
		return "", false
	}
	h.audit.Record(context.Background(), "operator", "", "command", nil)
	return cid, true
}

// StreamControl sends stream.start/stop to the device and audits it.
func (h *Hub) StreamControl(deviceID, action string, fps, kbps int) bool {
	var env *api.Envelope
	switch action {
	case "start":
		env = &api.Envelope{V: 2, T: api.TypeStreamStart, D: deviceID,
			P: api.StreamStartPayload{Codec: "h264", MaxFps: fps, MaxBitrateKbps: kbps, DisplayID: 0}}
	case "stop":
		env = &api.Envelope{V: 2, T: api.TypeStreamStop, D: deviceID}
	default:
		return false
	}
	if !h.SendToDevice(deviceID, env) {
		return false
	}
	h.audit.Record(context.Background(), "operator", "", "stream."+action, nil)
	return true
}

// redecode helpers (shared with hub.go).

func encAny(v any) ([]byte, error) { return cbor.Marshal(v) }

func decodeAny(raw []byte, out any) error { return cbor.Unmarshal(raw, out) }
