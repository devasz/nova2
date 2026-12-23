package registry

import (
	"context"
	"encoding/json"
	"fmt"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

// PG is the Postgres-backed Registry (pgx v5 pool).
type PG struct {
	pool *pgxpool.Pool
}

// NewPG connects and applies the embedded schema idempotently.
func NewPG(ctx context.Context, dsn string) (*PG, error) {
	pool, err := pgxpool.New(ctx, dsn)
	if err != nil {
		return nil, err
	}
	if err := pool.Ping(ctx); err != nil {
		pool.Close()
		return nil, err
	}
	if err := migrate(ctx, pool); err != nil {
		pool.Close()
		return nil, err
	}
	return &PG{pool: pool}, nil
}

func (p *PG) Close() { p.pool.Close() }

// migrate applies plain CREATE TABLE IF NOT EXISTS statements (CONTRACTS §6).
func migrate(ctx context.Context, pool *pgxpool.Pool) error {
	stmts := []string{
		`CREATE TABLE IF NOT EXISTS devices(
			device_id TEXT PRIMARY KEY,
			model TEXT NOT NULL DEFAULT '',
			manufacturer TEXT NOT NULL DEFAULT '',
			sdk_int INT NOT NULL DEFAULT 0,
			app_ver TEXT NOT NULL DEFAULT '',
			pubkey BYTEA,
			attestation BYTEA,
			enrolled_at TIMESTAMPTZ,
			revoked_at TIMESTAMPTZ,
			last_seen TIMESTAMPTZ,
			route_generation BIGINT NOT NULL DEFAULT 0,
			caps JSONB NOT NULL DEFAULT '{}'
		)`,
		`CREATE TABLE IF NOT EXISTS enrollments(
			id BIGSERIAL PRIMARY KEY,
			device_id TEXT NOT NULL,
			pubkey BYTEA,
			attestation BYTEA,
			status TEXT NOT NULL CHECK (status IN ('pending','approved','denied')),
			created_at TIMESTAMPTZ NOT NULL DEFAULT now()
		)`,
		`CREATE TABLE IF NOT EXISTS audit_log(
			id BIGSERIAL PRIMARY KEY,
			ts TIMESTAMPTZ NOT NULL DEFAULT now(),
			actor TEXT NOT NULL,
			device_id TEXT NOT NULL DEFAULT '',
			action TEXT NOT NULL,
			detail JSONB NOT NULL DEFAULT '{}'
		)`,
		`CREATE TABLE IF NOT EXISTS telemetry_batches(
			batch_id TEXT PRIMARY KEY,
			device_id TEXT NOT NULL,
			received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
			count INT NOT NULL DEFAULT 0
		)`,
		`CREATE TABLE IF NOT EXISTS telemetry_events(
			batch_id TEXT NOT NULL REFERENCES telemetry_batches ON DELETE CASCADE,
			event JSONB NOT NULL
		)`,
	}
	for _, s := range stmts {
		if _, err := pool.Exec(ctx, s); err != nil {
			return fmt.Errorf("migrate: %w", err)
		}
	}
	return nil
}

func (p *PG) UpsertDevice(ctx context.Context, d *Device) error {
	_, err := p.pool.Exec(ctx, `
		INSERT INTO devices(device_id, model, manufacturer, sdk_int, app_ver, last_seen, route_generation)
		VALUES($1,$2,$3,$4,$5,COALESCE($6, now()),$7)
		ON CONFLICT (device_id) DO UPDATE SET
			model=EXCLUDED.model, manufacturer=EXCLUDED.manufacturer,
			sdk_int=EXCLUDED.sdk_int, app_ver=EXCLUDED.app_ver,
			last_seen=COALESCE(EXCLUDED.last_seen, devices.last_seen),
			route_generation=EXCLUDED.route_generation`,
		d.DeviceID, d.Model, d.Manufacturer, d.SdkInt, d.AppVer, d.LastSeen, d.RouteGeneration)
	return err
}

func scanDevice(row pgx.Row) (*Device, error) {
	var d Device
	var caps []byte
	err := row.Scan(&d.DeviceID, &d.Model, &d.Manufacturer, &d.SdkInt, &d.AppVer,
		&d.Pubkey, &d.Attestation, &d.EnrolledAt, &d.RevokedAt, &d.LastSeen,
		&d.RouteGeneration, &caps)
	if err == pgx.ErrNoRows {
		return nil, ErrNotFound
	}
	if err != nil {
		return nil, err
	}
	d.Caps = caps
	return &d, nil
}

const deviceCols = `device_id, model, manufacturer, sdk_int, app_ver, pubkey, attestation,
	enrolled_at, revoked_at, last_seen, route_generation, caps`

func (p *PG) GetDevice(ctx context.Context, deviceID string) (*Device, error) {
	return scanDevice(p.pool.QueryRow(ctx, `SELECT `+deviceCols+` FROM devices WHERE device_id=$1`, deviceID))
}

func (p *PG) ListDevices(ctx context.Context) ([]*Device, error) {
	rows, err := p.pool.Query(ctx, `SELECT `+deviceCols+` FROM devices ORDER BY device_id`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []*Device
	for rows.Next() {
		d, err := scanDevice(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, d)
	}
	return out, rows.Err()
}

func (p *PG) MarkRevoked(ctx context.Context, deviceID string) error {
	ct, err := p.pool.Exec(ctx, `UPDATE devices SET revoked_at=now() WHERE device_id=$1 AND revoked_at IS NULL`, deviceID)
	if err != nil {
		return err
	}
	if ct.RowsAffected() == 0 {
		return ErrNotFound
	}
	return nil
}

func (p *PG) SetPubkey(ctx context.Context, deviceID string, pubkey, attest []byte) error {
	ct, err := p.pool.Exec(ctx, `
		UPDATE devices SET pubkey=$2, attestation=$3, enrolled_at=now() WHERE device_id=$1`, deviceID, pubkey, attest)
	if err != nil {
		return err
	}
	if ct.RowsAffected() == 0 {
		return ErrNotFound
	}
	return nil
}

func (p *PG) CreateEnrollment(ctx context.Context, deviceID string, pubkey, attest []byte) (*Enrollment, error) {
	var e Enrollment
	err := p.pool.QueryRow(ctx, `
		INSERT INTO enrollments(device_id, pubkey, attestation, status)
		VALUES($1,$2,$3,'pending')
		RETURNING id, device_id, pubkey, attestation, status, created_at`,
		deviceID, pubkey, attest).
		Scan(&e.ID, &e.DeviceID, &e.Pubkey, &e.Attestation, &e.Status, &e.CreatedAt)
	if err != nil {
		return nil, err
	}
	return &e, nil
}

const enrollCols = `id, device_id, pubkey, attestation, status, created_at`

func scanEnrollment(row pgx.Row) (*Enrollment, error) {
	var e Enrollment
	err := row.Scan(&e.ID, &e.DeviceID, &e.Pubkey, &e.Attestation, &e.Status, &e.CreatedAt)
	if err == pgx.ErrNoRows {
		return nil, ErrNotFound
	}
	if err != nil {
		return nil, err
	}
	return &e, nil
}

func (p *PG) GetEnrollment(ctx context.Context, id int64) (*Enrollment, error) {
	return scanEnrollment(p.pool.QueryRow(ctx, `SELECT `+enrollCols+` FROM enrollments WHERE id=$1`, id))
}

func (p *PG) ListEnrollments(ctx context.Context, status string) ([]*Enrollment, error) {
	q := `SELECT ` + enrollCols + ` FROM enrollments`
	args := []any{}
	if status != "" {
		q += ` WHERE status=$1`
		args = append(args, status)
	}
	q += ` ORDER BY id`
	rows, err := p.pool.Query(ctx, q, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []*Enrollment
	for rows.Next() {
		e, err := scanEnrollment(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, e)
	}
	return out, rows.Err()
}

func (p *PG) SetEnrollmentStatus(ctx context.Context, id int64, status string) (*Enrollment, error) {
	return scanEnrollment(p.pool.QueryRow(ctx,
		`UPDATE enrollments SET status=$2 WHERE id=$1 RETURNING `+enrollCols, id, status))
}

func (p *PG) LatestEnrollmentFor(ctx context.Context, deviceID string) (*Enrollment, error) {
	return scanEnrollment(p.pool.QueryRow(ctx,
		`SELECT `+enrollCols+` FROM enrollments WHERE device_id=$1 ORDER BY id DESC LIMIT 1`, deviceID))
}

func (p *PG) SaveTelemetryBatch(ctx context.Context, batchID, deviceID string, count int, events []map[string]any) error {
	tx, err := p.pool.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	// Idempotent: existing batch_id short-circuits (INSERT ... ON CONFLICT DO NOTHING).
	tag, err := tx.Exec(ctx, `
		INSERT INTO telemetry_batches(batch_id, device_id, count)
		VALUES($1,$2,$3) ON CONFLICT (batch_id) DO NOTHING`, batchID, deviceID, count)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return nil // already persisted
	}
	for _, ev := range events {
		raw, err := json.Marshal(ev)
		if err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, `INSERT INTO telemetry_events(batch_id, event) VALUES($1,$2)`, batchID, raw); err != nil {
			return err
		}
	}
	return tx.Commit(ctx)
}

func (p *PG) InsertAudit(ctx context.Context, e *AuditEntry) error {
	raw, _ := json.Marshal(e.Detail)
	return p.pool.QueryRow(ctx, `
		INSERT INTO audit_log(actor, device_id, action, detail)
		VALUES($1,$2,$3,$4) RETURNING id, ts`,
		e.Actor, e.Device, e.Action, raw).Scan(&e.ID, &e.Ts)
}

func (p *PG) ListAudit(ctx context.Context, limit int, device string) ([]*AuditEntry, error) {
	if limit <= 0 || limit > 1000 {
		limit = 200
	}
	q := `SELECT id, ts, actor, device_id, action, detail FROM audit_log`
	args := []any{}
	if device != "" {
		q += ` WHERE device_id=$1`
		args = append(args, device)
	}
	q += fmt.Sprintf(` ORDER BY id DESC LIMIT %d`, limit)
	rows, err := p.pool.Query(ctx, q, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []*AuditEntry
	for rows.Next() {
		var e AuditEntry
		var raw []byte
		if err := rows.Scan(&e.ID, &e.Ts, &e.Actor, &e.Device, &e.Action, &raw); err != nil {
			return nil, err
		}
		if len(raw) > 0 {
			_ = json.Unmarshal(raw, &e.Detail)
		}
		out = append(out, &e)
	}
	return out, rows.Err()
}

// Ping reports pool liveness (health checks / test skips).
func (p *PG) Ping(ctx context.Context) error { return p.pool.Ping(ctx) }

var _ = time.Now // keep time import if schema evolves
