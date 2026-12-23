// Package registry: device/enrollment/audit/telemetry persistence.
// Interface keeps the WS session layer DB-less for tests.
package registry

import (
	"context"
	"errors"
	"time"
)

var (
	ErrNotFound = errors.New("not found")
	ErrConflict = errors.New("conflict")
)

// Device is a registered device row.
type Device struct {
	DeviceID        string     `json:"deviceId"`
	Model           string     `json:"model"`
	Manufacturer    string     `json:"manufacturer"`
	SdkInt          int        `json:"sdkInt"`
	AppVer          string     `json:"appVer,omitempty"`
	Pubkey          []byte     `json:"-"`
	Attestation     []byte     `json:"-"`
	EnrolledAt      *time.Time `json:"enrolledAt,omitempty"`
	RevokedAt       *time.Time `json:"revokedAt,omitempty"`
	LastSeen        *time.Time `json:"lastSeen,omitempty"`
	RouteGeneration int64      `json:"routeGeneration"`
	Caps            []byte     `json:"caps,omitempty"` // JSONB bytes
}

// Enrollment is a pending/approved/denied enrollment request.
type Enrollment struct {
	ID          int64     `json:"id"`
	DeviceID    string    `json:"deviceId"`
	Pubkey      []byte    `json:"-"`
	Attestation []byte    `json:"-"`
	Status      string    `json:"status"`
	CreatedAt   time.Time `json:"createdAt"`
}

// AuditEntry is one insert-only audit row.
type AuditEntry struct {
	ID     int64          `json:"id"`
	Ts     time.Time      `json:"ts"`
	Actor  string         `json:"actor"`
	Device string         `json:"device"`
	Action string         `json:"action"`
	Detail map[string]any `json:"detail"`
}

// Registry is the storage contract used by api/session/audit.
type Registry interface {
	// Devices
	UpsertDevice(ctx context.Context, d *Device) error
	GetDevice(ctx context.Context, deviceID string) (*Device, error)
	ListDevices(ctx context.Context) ([]*Device, error)
	MarkRevoked(ctx context.Context, deviceID string) error
	SetPubkey(ctx context.Context, deviceID string, pubkey, attest []byte) error

	// Enrollments
	CreateEnrollment(ctx context.Context, deviceID string, pubkey, attest []byte) (*Enrollment, error)
	GetEnrollment(ctx context.Context, id int64) (*Enrollment, error)
	ListEnrollments(ctx context.Context, status string) ([]*Enrollment, error)
	SetEnrollmentStatus(ctx context.Context, id int64, status string) (*Enrollment, error)
	LatestEnrollmentFor(ctx context.Context, deviceID string) (*Enrollment, error)

	// Telemetry (idempotent by batch_id)
	SaveTelemetryBatch(ctx context.Context, batchID, deviceID string, count int, events []map[string]any) error

	// Audit (insert-only)
	InsertAudit(ctx context.Context, e *AuditEntry) error
	ListAudit(ctx context.Context, limit int, device string) ([]*AuditEntry, error)
}
