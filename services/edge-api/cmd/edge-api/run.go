package main

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"sync/atomic"
	"time"

	grpcadapter "github.com/icrona/atlas/services/edge-api/internal/adapter/grpc"
	httpadapter "github.com/icrona/atlas/services/edge-api/internal/adapter/http"
	"github.com/icrona/atlas/services/edge-api/internal/app"
	"github.com/icrona/atlas/services/edge-api/internal/config"
)

// drainTimeout is how long requests in flight may take once the service is stopping.
const drainTimeout = 25 * time.Second

// serve opens the two ports and runs until ctx ends.
func serve(ctx context.Context, cfg config.Config, logger *slog.Logger) error {
	var listen net.ListenConfig
	apiListener, err := listen.Listen(ctx, "tcp", cfg.HTTPAddr)
	if err != nil {
		return fmt.Errorf("API port: %w", err)
	}
	opsListener, err := listen.Listen(ctx, "tcp", cfg.OpsAddr)
	if err != nil {
		_ = apiListener.Close()
		return fmt.Errorf("operations port: %w", err)
	}
	return run(ctx, cfg, logger, apiListener, opsListener)
}

// run serves on the two listeners until ctx ends, then stops: it fails readiness, stops accepting, finishes the
// requests in flight and closes the connection to the ledger. The tests pass their own listeners.
func run(ctx context.Context, cfg config.Config, logger *slog.Logger, apiListener, opsListener net.Listener) error {
	closeListeners := func() {
		_ = apiListener.Close()
		_ = opsListener.Close()
	}
	signed, err := openSigned(ctx, cfg, logger)
	if err != nil {
		closeListeners()
		return err
	}
	defer signed.close()
	ledger, err := grpcadapter.Dial(cfg.LedgerAddr, signed.tokenKey)
	if err != nil {
		closeListeners()
		return err
	}
	defer func() {
		if err := ledger.Close(); err != nil {
			logger.Warn("closing the ledger connection", "error", err.Error())
		}
	}()

	var stopping atomic.Bool
	apiServer := newServer(
		httpadapter.NewAPI(app.NewBalances(ledger), cfg.Profile.DevRoutes(), signed.guards, logger), logger)
	opsServer := newServer(httpadapter.NewOps(stopping.Load, signed.ready), logger)

	failed := make(chan error, 2)
	go func() { failed <- apiServer.Serve(apiListener) }()
	go func() { failed <- opsServer.Serve(opsListener) }()
	logger.Info("edge-api started", "profile", string(cfg.Profile),
		"http", apiListener.Addr().String(), "ops", opsListener.Addr().String())

	select {
	case <-ctx.Done():
	case err := <-failed:
		_ = apiServer.Close()
		_ = opsServer.Close()
		return fmt.Errorf("serving: %w", err)
	}

	stopping.Store(true)
	logger.Info("stopping")
	drain, cancel := context.WithTimeout(context.Background(), drainTimeout)
	defer cancel()
	// The operations port stays open while the API drains, so that /readyz can be seen failing.
	err = apiServer.Shutdown(drain)
	if err != nil {
		_ = apiServer.Close()
		err = fmt.Errorf("requests still in flight after %s: %w", drainTimeout, err)
	}
	if opsErr := opsServer.Shutdown(drain); opsErr != nil {
		_ = opsServer.Close()
		err = errors.Join(err, fmt.Errorf("operations port: %w", opsErr))
	}
	logger.Info("stopped")
	return err
}

// newServer bounds how long a slow or silent client can hold a connection.
func newServer(handler http.Handler, logger *slog.Logger) *http.Server {
	return &http.Server{
		Handler:           handler,
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       10 * time.Second,
		WriteTimeout:      10 * time.Second,
		IdleTimeout:       60 * time.Second,
		MaxHeaderBytes:    16 << 10,
		ErrorLog:          slog.NewLogLogger(logger.Handler(), slog.LevelWarn),
	}
}
