// Command edge-api is the front door of Atlas. With the argument "healthcheck" it asks a running instance
// whether it is ready, because the image has no shell or curl.
package main

import (
	"context"
	"log/slog"
	"os"
	"os/signal"
	"syscall"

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

	ctx, stop := signalContext(context.Background())
	defer stop()
	if err := serve(ctx, cfg, logger); err != nil {
		logger.Error("edge-api failed", "error", err.Error())
		os.Exit(1)
	}
}

// signalContext ends when the process is told to stop.
func signalContext(parent context.Context) (context.Context, context.CancelFunc) {
	return signal.NotifyContext(parent, syscall.SIGTERM, os.Interrupt)
}
