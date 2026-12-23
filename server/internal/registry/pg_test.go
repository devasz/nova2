package registry

import (
	"context"
	"os"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
)

// testDSN from NOVA2_TEST_DB; tests skip gracefully when no Postgres reachable.
func testPG(t *testing.T) *PG {
	t.Helper()
	dsn := os.Getenv("NOVA2_TEST_DB")
	if dsn == "" {
		t.Skip("NOVA2_TEST_DB not set; skipping Postgres test")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	pg, err := NewPG(ctx, dsn)
	if err != nil {
		t.Skipf("postgres unreachable: %v", err)
	}
	t.Cleanup(pg.Close)
	return pg
}

func TestPGDeviceLifecycle(t *testing.T) {
	pg := testPG(t)
	ctx := context.Background()
	id := "pgtest-" + time.Now().Format("150405.000000000")

	require.NoError(t, pg.UpsertDevice(ctx, &Device{DeviceID: id, Model: "M", Manufacturer: "X", SdkInt: 36}))
	d, err := pg.GetDevice(ctx, id)
	require.NoError(t, err)
	require.Equal(t, "M", d.Model)

	// Enrollment roundtrip.
	e, err := pg.CreateEnrollment(ctx, id, []byte("pub"), []byte("att"))
	require.NoError(t, err)
	got, err := pg.SetEnrollmentStatus(ctx, e.ID, "approved")
	require.NoError(t, err)
	require.Equal(t, "approved", got.Status)

	require.NoError(t, pg.SetPubkey(ctx, id, []byte("pub"), []byte("att")))
	d, err = pg.GetDevice(ctx, id)
	require.NoError(t, err)
	require.Equal(t, []byte("pub"), d.Pubkey)
	require.NotNil(t, d.EnrolledAt)

	// Telemetry idempotency.
	events := []map[string]any{{"id": "e1", "kind": "ui"}}
	require.NoError(t, pg.SaveTelemetryBatch(ctx, "batch-"+id, id, 1, events))
	require.NoError(t, pg.SaveTelemetryBatch(ctx, "batch-"+id, id, 1, events)) // dup ok

	// Audit.
	require.NoError(t, pg.InsertAudit(ctx, &AuditEntry{Actor: "operator", Device: id, Action: "test", Detail: map[string]any{"k": "v"}}))
	list, err := pg.ListAudit(ctx, 10, id)
	require.NoError(t, err)
	require.NotEmpty(t, list)

	// Revoke.
	require.NoError(t, pg.MarkRevoked(ctx, id))
	require.ErrorIs(t, pg.MarkRevoked(ctx, id), ErrNotFound) // second time: already revoked → no rows
}
