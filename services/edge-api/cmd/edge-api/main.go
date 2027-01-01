// Command edge-api is the front door of Atlas. With the argument "healthcheck" it asks a running instance
// whether it is ready, because the image has no shell or curl.
package main

import (
	"context"
	"log/slog"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/icrona/atlas/services/edge-api/internal/adapter/telemetry"
	"github.com/icrona/atlas/services/edge-api/internal/config"
)

func main() {
	logger := slog.New(slog.NewJSONHandler(os.Stdout, nil))

	if len(os.Args) > 1 {
		if len(os.Args) > 2 || os.Args[1] != "healthcheck" {
			logger.Error(`unknown arguments: the only one is "healthcheck"`)
			os.Exit(2)
		}
		if err := healthcheck(config.OpsAddr(os.Getenv)); err != nil {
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
		logger.Error("edge-api failed", "error", err.Error())
		os.Exit(1)
	}
}

// telemetryFlushTimeout is how long the last telemetry may take to leave. With the time to finish requests it stays
// under the 40 seconds after which the container is killed.
const telemetryFlushTimeout = 5 * time.Second

// runUntilStopped sets up telemetry, serves until the process is told to stop, and sends what telemetry is still buffered.
func runUntilStopped(cfg config.Config, stdout slog.Handler) error {
	ctx, stop := signalContext(context.Background())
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

// signalContext ends when the process is told to stop.
func signalContext(parent context.Context) (context.Context, context.CancelFunc) {
	return signal.NotifyContext(parent, syscall.SIGTERM, os.Interrupt)
}
