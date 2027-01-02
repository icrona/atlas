package main

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"sync"
	"time"

	"github.com/icrona/atlas/sim/bank-sim/internal/api"
	"github.com/icrona/atlas/sim/bank-sim/internal/config"
	"github.com/icrona/atlas/sim/bank-sim/internal/delivery"
	"github.com/icrona/atlas/sim/bank-sim/internal/store"
)

const (
	// drainTimeout is how long requests in flight may take once the simulator is stopping.
	drainTimeout = 10 * time.Second
	// attemptTimeout is longer than Atlas's own deadline of 3 seconds, so that its answer is heard.
	attemptTimeout = 5 * time.Second
	retriesAtOnce  = 4
	pollInterval   = 100 * time.Millisecond
)

// serve opens the port and runs until ctx ends.
func serve(ctx context.Context, cfg config.Config, logger *slog.Logger) error {
	var listen net.ListenConfig
	listener, err := listen.Listen(ctx, "tcp", cfg.HTTPAddr)
	if err != nil {
		return fmt.Errorf("API port: %w", err)
	}
	return run(ctx, cfg, logger, listener)
}

// run serves the API and sends notifications until ctx ends. The tests pass their own listener.
func run(ctx context.Context, cfg config.Config, logger *slog.Logger, listener net.Listener) (err error) {
	database, err := store.Open(cfg.DBPath)
	if err != nil {
		_ = listener.Close()
		return err
	}
	defer func() { err = errors.Join(err, database.Close()) }()

	worker, err := delivery.New(delivery.Config{
		Store: database, URL: cfg.AtlasURL, Secret: cfg.Secret, Logger: logger, Now: time.Now,
		AttemptTimeout: attemptTimeout, Retries: retriesAtOnce, Poll: pollInterval,
	})
	if err != nil {
		_ = listener.Close()
		return err
	}
	ready := func() error {
		if !worker.Running() {
			return errors.New("the delivery worker is not running")
		}
		return database.Ping()
	}
	server := &http.Server{
		Handler:           api.New(database, time.Now, ready, logger),
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       10 * time.Second,
		WriteTimeout:      10 * time.Second,
		IdleTimeout:       60 * time.Second,
		MaxHeaderBytes:    16 << 10,
		ErrorLog:          slog.NewLogLogger(logger.Handler(), slog.LevelWarn),
	}

	// The worker stops before the database is closed.
	working, stopWorking := context.WithCancel(ctx)
	var work sync.WaitGroup
	work.Go(func() { worker.Run(working) })
	defer work.Wait()
	defer stopWorking()

	failed := make(chan error, 1)
	go func() { failed <- server.Serve(listener) }()
	logger.Info("bank-sim started", "profile", cfg.Profile, "http", listener.Addr().String())

	select {
	case <-ctx.Done():
	case err := <-failed:
		_ = server.Close()
		return fmt.Errorf("serving: %w", err)
	}

	logger.Info("stopping")
	drain, cancel := context.WithTimeout(context.Background(), drainTimeout)
	defer cancel()
	if err := server.Shutdown(drain); err != nil {
		_ = server.Close()
		return fmt.Errorf("requests still in flight after %s: %w", drainTimeout, err)
	}
	return nil
}
