// Command gateway: nova2 single-binary operator gateway (WS /gw + HTTP /api/v1).
package main

import (
	"context"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/rs/zerolog"

	apiserver "nova2/server/internal/api"
	"nova2/server/internal/audit"
	"nova2/server/internal/bus"
	"nova2/server/internal/registry"
	"nova2/server/internal/session"
)

func env(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

func main() {
	log := zerolog.New(zerolog.ConsoleWriter{Out: os.Stderr, TimeFormat: time.RFC3339}).
		With().Timestamp().Logger()

	listen := env("NOVA2_LISTEN", ":8080")
	dsn := os.Getenv("NOVA2_DB")
	opToken := env("NOVA2_OPERATOR_TOKEN", "dev-operator-token")
	strictAttest := env("NOVA2_STRICT_ATTEST", "0") == "1"

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, os.Interrupt)
	defer stop()

	if dsn == "" {
		log.Warn().Msg("NOVA2_DB empty — using in-memory registry (data lost on exit)")
	}
	var reg registry.Registry = registry.NewMem()
	if dsn != "" && dsn != "memory" {
		pg, err := registry.NewPG(ctx, dsn)
		if err != nil {
			log.Fatal().Err(err).Msg("postgres unavailable")
		}
		defer pg.Close()
		reg = pg
		log.Info().Msg("postgres registry ready")
	}

	b := bus.NewMem()
	aud := audit.New(reg, log)
	hub := session.NewHub(session.Config{
		OperatorToken: opToken,
		StrictAttest:  strictAttest,
	}, reg, log, aud, b)

	srv := &http.Server{
		Addr:              listen,
		Handler:           (&apiserver.Server{Reg: reg, Hub: hub, Aud: aud, Log: log, Token: opToken}).Mux(),
		ReadHeaderTimeout: 10 * time.Second,
	}

	go func() {
		<-ctx.Done()
		shCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		_ = srv.Shutdown(shCtx)
	}()

	log.Info().Str("listen", listen).Msg("gateway starting")
	if err := srv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
		log.Fatal().Err(err).Msg("listen")
	}
	log.Info().Msg("gateway stopped")
}
