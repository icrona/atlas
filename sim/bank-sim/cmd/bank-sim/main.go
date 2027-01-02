// Command bank-sim is the simulated bank of Atlas. With the argument "healthcheck" it asks a running instance
// whether it is ready, because the image has no shell or curl.
package main

import (
	"context"
	"log/slog"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/icrona/atlas/sim/bank-sim/internal/config"
	"github.com/icrona/atlas/sim/bank-sim/internal/telemetry"
)

// telemetryFlushTimeout is how long the last telemetry may take to leave.
const telemetryFlushTimeout = 5 * time.Second

func main() {
	logger := slog.New(slog.NewJSONHandler(os.Stdout, nil))

	if len(os.Args) > 1 {
		if len(os.Args) > 2 || os.Args[1] != "healthcheck" {
			logger.Error(`unknown arguments: the only one is "healthcheck"`)
			os.Exit(2)
		}
		if err := healthcheck(config.HTTPAddr(os.Getenv)); err != nil {
			logger.Error("not ready", "error", err.Error())
			os.Exit(1)
		}
		return
	}

	cfg, err := config.Load(os.Getenv)
	if err != nil {
		logger.Error("invalid configuration", "error", err.Error())
		os.Exit(1)
	}
	if err := runUntilStopped(cfg, logger.Handler()); err != nil {
		logger.Error("bank-sim failed", "error", err.Error())
		os.Exit(1)
	}
}

// runUntilStopped sets up telemetry, serves until the process is told to stop, and sends what telemetry is buffered.
func runUntilStopped(cfg config.Config, stdout slog.Handler) error {
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, os.Interrupt)
	defer stop()

	logger, shutdown, err := telemetry.Start(ctx, cfg.OTLPEndpoint != "", stdout)
	if err != nil {
		return err
	}
	defer func() {
		flush, cancel := context.WithTimeout(context.Background(), telemetryFlushTimeout)
		defer cancel()
		if err := shutdown(flush); err != nil {
			slog.New(stdout).Warn("sending the last telemetry", "error", err.Error())
		}
	}()

	return serve(ctx, cfg, logger)
}
