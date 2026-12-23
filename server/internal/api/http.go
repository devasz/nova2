// Package api: operator HTTP surface (/api/v1) per CONTRACTS §4.
package api

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/rs/zerolog"

	"nova2/server/internal/audit"
	"nova2/server/internal/auth"
	"nova2/server/internal/registry"
)

// Hub is the slice of *session.Hub the HTTP layer needs (breaks import cycle).
type Hub interface {
	HandleWS(w http.ResponseWriter, r *http.Request)
	OnlineDevices() map[string]bool
	ApproveEnrollment(ctx context.Context, id int64) (*registry.Enrollment, error)
	DenyEnrollment(ctx context.Context, id int64) (*registry.Enrollment, error)
	RevokeDevice(ctx context.Context, deviceID string) error
	SendCommand(deviceID string, payload any) (string, bool)
	SendGenericCommand(deviceID, typ string, payload any) (string, bool)
	StreamControl(deviceID, action string, fps, kbps int) bool
	LatestScreenshot(deviceID string) ([]byte, bool)
}

// Server wires the HTTP API.
type Server struct {
	Reg   registry.Registry
	Hub   Hub
	Aud   *audit.Logger
	Log   zerolog.Logger
	Token string
}

func (s *Server) writeErr(w http.ResponseWriter, code int, msg string) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(map[string]string{"error": msg})
}

func (s *Server) writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func (s *Server) readJSON(w http.ResponseWriter, r *http.Request, out any) bool {
	body, err := io.ReadAll(io.LimitReader(r.Body, 1<<20))
	if err != nil || len(body) == 0 {
		s.writeErr(w, 400, "bad body")
		return false
	}
	if err := json.Unmarshal(body, out); err != nil {
		s.writeErr(w, 400, "bad json")
		return false
	}
	return true
}

// Mux builds the /api/v1 routes (all bearer-protected) plus the raw WS handler.
func (s *Server) Mux() *http.ServeMux {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /api/v1/enrollments", s.Bearer(s.handleCreateEnrollment))
	mux.HandleFunc("GET /api/v1/enrollments", s.Bearer(s.handleListEnrollments))
	mux.HandleFunc("POST /api/v1/enrollments/{id}/approve", s.Bearer(s.handleApprove))
	mux.HandleFunc("POST /api/v1/enrollments/{id}/deny", s.Bearer(s.handleDeny))
	mux.HandleFunc("GET /api/v1/devices", s.Bearer(s.handleListDevices))
	mux.HandleFunc("GET /api/v1/devices/{id}", s.Bearer(s.handleGetDevice))
	mux.HandleFunc("POST /api/v1/devices/{id}/command", s.Bearer(s.handleCommand))
	mux.HandleFunc("POST /api/v1/devices/{id}/cmd", s.Bearer(s.handleGenericCmd))
	mux.HandleFunc("POST /api/v1/devices/{id}/stream", s.Bearer(s.handleStream))
	mux.HandleFunc("POST /api/v1/devices/{id}/revoke", s.Bearer(s.handleRevoke))
	mux.HandleFunc("GET /api/v1/devices/{id}/screenshot", s.Bearer(s.handleScreenshot))
	mux.HandleFunc("GET /api/v1/audit", s.Bearer(s.handleAudit))
	mux.HandleFunc("GET /api/v1/strategies", s.handleStrategy)
	mux.HandleFunc("/gw", s.Hub.HandleWS)
	return mux
}

// Bearer wraps operator-token auth + login-failure audit.
func (s *Server) Bearer(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		h := r.Header.Get("Authorization")
		const p = "Bearer "
		if !strings.HasPrefix(h, p) || strings.TrimPrefix(h, p) != s.opToken(r) {
			s.Aud.Record(r.Context(), "operator", "", "login.failure", map[string]any{"path": r.URL.Path})
			s.writeErr(w, 401, "unauthorized")
			return
		}
		next(w, r)
	}
}

// opToken is resolved by main and injected; default set at construction.
func (s *Server) opToken(*http.Request) string { return s.Token }

// Token is the operator bearer token (env NOVA2_OPERATOR_TOKEN).
var _ = auth.Skew // keep auth import for future helpers

// ---- handlers ----

type createEnrollReq struct {
	DeviceID       string `json:"deviceId"`
	PubkeyB64      string `json:"pubkeyB64"`
	AttestationB64 string `json:"attestationB64,omitempty"`
}

func (s *Server) handleCreateEnrollment(w http.ResponseWriter, r *http.Request) {
	var req createEnrollReq
	if !s.readJSON(w, r, &req) || req.DeviceID == "" || req.PubkeyB64 == "" {
		s.writeErr(w, 400, "deviceId and pubkeyB64 required")
		return
	}
	pub, err := base64.StdEncoding.DecodeString(req.PubkeyB64)
	if err != nil {
		s.writeErr(w, 400, "bad pubkeyB64")
		return
	}
	var attest []byte
	if req.AttestationB64 != "" {
		if attest, err = base64.StdEncoding.DecodeString(req.AttestationB64); err != nil {
			s.writeErr(w, 400, "bad attestationB64")
			return
		}
	}
	e, err := s.Reg.CreateEnrollment(r.Context(), req.DeviceID, pub, attest)
	if err != nil {
		s.writeErr(w, 500, err.Error())
		return
	}
	s.writeJSON(w, 201, map[string]any{"id": e.ID, "status": e.Status})
}

func (s *Server) handleListEnrollments(w http.ResponseWriter, r *http.Request) {
	list, err := s.Reg.ListEnrollments(r.Context(), r.URL.Query().Get("status"))
	if err != nil {
		s.writeErr(w, 500, err.Error())
		return
	}
	if list == nil {
		list = []*registry.Enrollment{}
	}
	s.writeJSON(w, 200, list)
}

func (s *Server) pathID(r *http.Request) (int64, error) {
	return strconv.ParseInt(r.PathValue("id"), 10, 64)
}

func (s *Server) handleApprove(w http.ResponseWriter, r *http.Request) {
	id, err := s.pathID(r)
	if err != nil {
		s.writeErr(w, 400, "bad id")
		return
	}
	e, err := s.Hub.ApproveEnrollment(r.Context(), id)
	if errors.Is(err, registry.ErrNotFound) {
		s.writeErr(w, 404, "no such enrollment")
		return
	}
	if err != nil {
		s.writeErr(w, 500, err.Error())
		return
	}
	s.writeJSON(w, 200, map[string]string{"status": e.Status})
}

func (s *Server) handleDeny(w http.ResponseWriter, r *http.Request) {
	id, err := s.pathID(r)
	if err != nil {
		s.writeErr(w, 400, "bad id")
		return
	}
	e, err := s.Hub.DenyEnrollment(r.Context(), id)
	if errors.Is(err, registry.ErrNotFound) {
		s.writeErr(w, 404, "no such enrollment")
		return
	}
	if err != nil {
		s.writeErr(w, 500, err.Error())
		return
	}
	s.writeJSON(w, 200, map[string]string{"status": e.Status})
}

func (s *Server) handleListDevices(w http.ResponseWriter, r *http.Request) {
	devs, err := s.Reg.ListDevices(r.Context())
	if err != nil {
		s.writeErr(w, 500, err.Error())
		return
	}
	online := s.Hub.OnlineDevices()
	out := make([]map[string]any, 0, len(devs))
	for _, d := range devs {
		out = append(out, deviceView(d, online[d.DeviceID]))
	}
	s.writeJSON(w, 200, out)
}

func deviceView(d *registry.Device, online bool) map[string]any {
	v := map[string]any{
		"deviceId": d.DeviceID, "model": d.Model, "manufacturer": d.Manufacturer,
		"sdkInt": d.SdkInt, "online": online, "enrolled": d.EnrolledAt != nil,
		"routeGeneration": d.RouteGeneration,
	}
	if d.LastSeen != nil {
		v["lastSeen"] = d.LastSeen.UTC().Format("2006-01-02T15:04:05Z07:00")
	}
	return v
}

func (s *Server) handleGetDevice(w http.ResponseWriter, r *http.Request) {
	d, err := s.Reg.GetDevice(r.Context(), r.PathValue("id"))
	if errors.Is(err, registry.ErrNotFound) {
		s.writeErr(w, 404, "no such device")
		return
	}
	if err != nil {
		s.writeErr(w, 500, err.Error())
		return
	}
	online := s.Hub.OnlineDevices()[d.DeviceID]
	v := deviceView(d, online)
	if len(d.Caps) > 0 {
		var caps any
		if json.Unmarshal(d.Caps, &caps) == nil {
			v["capabilities"] = caps
		}
	}
	s.writeJSON(w, 200, v)
}

func (s *Server) handleCommand(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	var payload map[string]any
	if !s.readJSON(w, r, &payload) {
		return
	}
	cid, ok := s.Hub.SendCommand(id, payload)
	if !ok {
		s.writeErr(w, 409, "device offline")
		return
	}
	s.writeJSON(w, 200, map[string]string{"cid": cid})
}

func (s *Server) handleGenericCmd(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	var req struct {
		Type string         `json:"type"`
		P    map[string]any `json:"p"`
	}
	if !s.readJSON(w, r, &req) {
		return
	}
	if req.Type == "" {
		s.writeErr(w, 400, "missing type")
		return
	}
	cid, ok := s.Hub.SendGenericCommand(id, req.Type, req.P)
	if !ok {
		s.writeErr(w, 409, "device offline or unknown type")
		return
	}
	s.writeJSON(w, 200, map[string]string{"cid": cid})
}

func (s *Server) handleStream(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	var req struct {
		Action         string `json:"action"`
		MaxFps         int    `json:"maxFps"`
		MaxBitrateKbps int    `json:"maxBitrateKbps"`
	}
	if !s.readJSON(w, r, &req) {
		return
	}
	if !s.Hub.StreamControl(id, req.Action, req.MaxFps, req.MaxBitrateKbps) {
		s.writeErr(w, 409, "device offline")
		return
	}
	s.writeJSON(w, 200, map[string]string{"status": "ok"})
}

func (s *Server) handleRevoke(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	if err := s.Hub.RevokeDevice(r.Context(), id); err != nil {
		if errors.Is(err, registry.ErrNotFound) {
			s.writeErr(w, 404, "no such device")
			return
		}
		s.writeErr(w, 500, err.Error())
		return
	}
	s.writeJSON(w, 200, map[string]string{"status": "revoked"})
}

func (s *Server) handleScreenshot(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	b, ok := s.Hub.LatestScreenshot(id)
	if !ok {
		s.writeErr(w, 503, "no screenshot available")
		return
	}
	w.Header().Set("Content-Type", "image/jpeg")
	w.Write(b)
}

// handleStrategy serves the R8 per-model config endpoint (no bearer: agents call it too).
func (s *Server) handleStrategy(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	s.writeJSON(w, 200, map[string]any{
		"ok":             true,
		"brand":          q.Get("brand"),
		"model":          q.Get("model"),
		"androidVersion": q.Get("androidVersion"),
		"stepIndex":      q.Get("stepIndex"),
		"updatedAt":      time.Now().Unix(),
	})
}

func (s *Server) handleAudit(w http.ResponseWriter, r *http.Request) {
	limit, _ := strconv.Atoi(r.URL.Query().Get("limit"))
	list, err := s.Aud.List(r.Context(), limit, r.URL.Query().Get("device"))
	if err != nil {
		s.writeErr(w, 500, err.Error())
		return
	}
	if list == nil {
		list = []*registry.AuditEntry{}
	}
	s.writeJSON(w, 200, list)
}
