package registry

import (
	"context"
	"encoding/json"
	"fmt"
	"sync"
	"time"
)

// Mem is the in-memory Registry for DB-less tests and dev runs.
type Mem struct {
	mu          sync.Mutex
	devices     map[string]*Device
	enrollments map[int64]*Enrollment
	nextID      int64
	audit       []*AuditEntry
	nextAudit   int64
	batches     map[string]bool
}

func NewMem() *Mem {
	return &Mem{
		devices:     map[string]*Device{},
		enrollments: map[int64]*Enrollment{},
		batches:     map[string]bool{},
	}
}

func (m *Mem) UpsertDevice(_ context.Context, d *Device) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	// MERGE, not replace: hello only carries presence info; enrollment state
	// (Pubkey/Attestation/EnrolledAt/RevokedAt) set elsewhere must survive.
	cp := *d
	if old, ok := m.devices[d.DeviceID]; ok {
		if old.LastSeen != nil && cp.LastSeen == nil {
			cp.LastSeen = old.LastSeen
		}
		if cp.Pubkey == nil {
			cp.Pubkey = old.Pubkey
		}
		if cp.Attestation == nil {
			cp.Attestation = old.Attestation
		}
		if cp.EnrolledAt == nil {
			cp.EnrolledAt = old.EnrolledAt
		}
		if cp.RevokedAt == nil {
			cp.RevokedAt = old.RevokedAt
		}
	}
	if cp.LastSeen == nil {
		now := time.Now()
		cp.LastSeen = &now
	}
	if cp.Caps == nil {
		cp.Caps = []byte("{}")
	}
	m.devices[d.DeviceID] = &cp
	return nil
}

func (m *Mem) GetDevice(_ context.Context, id string) (*Device, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	d, ok := m.devices[id]
	if !ok {
		return nil, ErrNotFound
	}
	cp := *d
	return &cp, nil
}

func (m *Mem) ListDevices(_ context.Context) ([]*Device, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	var out []*Device
	for _, d := range m.devices {
		cp := *d
		out = append(out, &cp)
	}
	return out, nil
}

func (m *Mem) MarkRevoked(_ context.Context, id string) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	d, ok := m.devices[id]
	if !ok || d.RevokedAt != nil {
		return ErrNotFound
	}
	now := time.Now()
	d.RevokedAt = &now
	return nil
}

func (m *Mem) SetPubkey(_ context.Context, id string, pubkey, attest []byte) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	d, ok := m.devices[id]
	if !ok {
		return ErrNotFound
	}
	d.Pubkey = pubkey
	d.Attestation = attest
	now := time.Now()
	d.EnrolledAt = &now
	return nil
}

func (m *Mem) CreateEnrollment(_ context.Context, deviceID string, pubkey, attest []byte) (*Enrollment, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.nextID++
	e := &Enrollment{
		ID: m.nextID, DeviceID: deviceID, Pubkey: pubkey, Attestation: attest,
		Status: "pending", CreatedAt: time.Now(),
	}
	m.enrollments[e.ID] = e
	cp := *e
	return &cp, nil
}

func (m *Mem) GetEnrollment(_ context.Context, id int64) (*Enrollment, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	e, ok := m.enrollments[id]
	if !ok {
		return nil, ErrNotFound
	}
	cp := *e
	return &cp, nil
}

func (m *Mem) ListEnrollments(_ context.Context, status string) ([]*Enrollment, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	var out []*Enrollment
	for _, e := range m.enrollments {
		if status == "" || e.Status == status {
			cp := *e
			out = append(out, &cp)
		}
	}
	return out, nil
}

func (m *Mem) SetEnrollmentStatus(_ context.Context, id int64, status string) (*Enrollment, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	e, ok := m.enrollments[id]
	if !ok {
		return nil, ErrNotFound
	}
	e.Status = status
	cp := *e
	return &cp, nil
}

func (m *Mem) LatestEnrollmentFor(_ context.Context, deviceID string) (*Enrollment, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	var best *Enrollment
	for _, e := range m.enrollments {
		if e.DeviceID == deviceID && (best == nil || e.ID > best.ID) {
			best = e
		}
	}
	if best == nil {
		return nil, ErrNotFound
	}
	cp := *best
	return &cp, nil
}

func (m *Mem) SaveTelemetryBatch(_ context.Context, batchID, deviceID string, count int, events []map[string]any) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.batches[batchID] {
		return nil // idempotent
	}
	m.batches[batchID] = true
	_ = deviceID
	_ = count
	_ = events
	return nil
}

func (m *Mem) InsertAudit(_ context.Context, e *AuditEntry) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.nextAudit++
	e.ID = m.nextAudit
	e.Ts = time.Now()
	if e.Detail == nil {
		e.Detail = map[string]any{}
	}
	m.audit = append(m.audit, e)
	return nil
}

func (m *Mem) ListAudit(_ context.Context, limit int, device string) ([]*AuditEntry, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if limit <= 0 || limit > 1000 {
		limit = 200
	}
	var out []*AuditEntry
	for i := len(m.audit) - 1; i >= 0 && len(out) < limit; i-- {
		e := m.audit[i]
		if device == "" || e.Device == device {
			cp := *e
			out = append(out, &cp)
		}
	}
	return out, nil
}

var _ Registry = (*Mem)(nil)

var _ = json.Marshal // reserved for future detail normalization
var _ = fmt.Sprintf
