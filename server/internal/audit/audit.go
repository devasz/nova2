// Package audit: insert-only audit logging with zerolog mirror (no PII, no device ids in logs).
package audit

import (
	"context"

	"github.com/rs/zerolog"

	"nova2/server/internal/registry"
)

// Logger writes audit rows and mirrors them to zerolog.
type Logger struct {
	reg registry.Registry
	log zerolog.Logger
}

func New(reg registry.Registry, log zerolog.Logger) *Logger {
	return &Logger{reg: reg, log: log.With().Str("comp", "audit").Logger()}
}

// Record inserts an audit entry. actor: "operator"|"device"|"system".
// detail must stay PII-free; device identifies via the registry row, never the log line.
func (a *Logger) Record(ctx context.Context, actor, device, action string, detail map[string]any) {
	if detail == nil {
		detail = map[string]any{}
	}
	e := &registry.AuditEntry{Actor: actor, Device: device, Action: action, Detail: detail}
	if err := a.reg.InsertAudit(ctx, e); err != nil {
		a.log.Error().Err(err).Str("action", action).Msg("audit insert failed")
		return
	}
	a.log.Info().Str("action", action).Str("actor", actor).Interface("detail", detail).Msg("audit")
}

func (a *Logger) List(ctx context.Context, limit int, device string) ([]*registry.AuditEntry, error) {
	return a.reg.ListAudit(ctx, limit, device)
}
