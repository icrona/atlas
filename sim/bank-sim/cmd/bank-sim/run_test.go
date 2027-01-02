package main

import (
	"context"
	"log/slog"
	"net"
	"net/http"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"go.opentelemetry.io/otel"
	sdktrace "go.opentelemetry.io/otel/sdk/trace"

	"github.com/icrona/atlas/sim/bank-sim/internal/config"
)

// eventually waits for something that another goroutine does.
func eventually(t *testing.T, what string, done func() bool) {
	t.Helper()
	deadline := time.Now().Add(10 * time.Second)
	for !done() {
		if time.Now().After(deadline) {
			t.Fatal("timed out: " + what)
		}
		time.Sleep(5 * time.Millisecond)
	}
}

func status(t *testing.T, method, url, body string) int {
	t.Helper()
	request, err := http.NewRequestWithContext(context.Background(), method, url, strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	response, err := http.DefaultClient.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = response.Body.Close() }()
	return response.StatusCode
}

func TestSlice11TheRunningSimulatorIsReadySendsAndStops(t *testing.T) {
	otel.SetTracerProvider(sdktrace.NewTracerProvider())
	atlas := newAtlas(t, &clock{now: time.Now()})
	cfg := config.Config{Profile: "ci", Secret: secret, AtlasURL: atlas.server.URL + path,
		DBPath: filepath.Join(t.TempDir(), "bank.db")}
	var listen net.ListenConfig
	listener, err := listen.Listen(context.Background(), "tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ctx, stop := context.WithCancel(context.Background())
	defer stop()
	stopped := make(chan error, 1)
	go func() { stopped <- run(ctx, cfg, slog.New(slog.DiscardHandler), listener) }()
	base := "http://" + listener.Addr().String()

	eventually(t, "readiness", func() bool { return status(t, http.MethodGet, base+"/readyz", "") == http.StatusOK })
	if got := status(t, http.MethodGet, base+"/livez", ""); got != http.StatusOK {
		t.Errorf("/livez %d", got)
	}
	if err := healthcheck(listener.Addr().String()); err != nil {
		t.Error(err)
	}
	if got := status(t, http.MethodPost, base+"/transfers", transfer("")); got != http.StatusCreated {
		t.Fatalf("transfer %d", got)
	}
	eventually(t, "the notification", func() bool { return len(atlas.received()) == 1 })
	if got := atlas.received()[0].traceparent; len(got) != 55 {
		t.Errorf("traceparent %q", got)
	}

	stop()
	select {
	case err := <-stopped:
		if err != nil {
			t.Error(err)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("did not stop")
	}
}

func TestSlice11ReadyzFailsWhenTheDatabaseIsClosed(t *testing.T) {
	s := newSim(t)
	if got, _ := s.request(http.MethodGet, "/readyz", ""); got != http.StatusOK {
		t.Fatalf("open: %d", got)
	}
	if err := s.store.Close(); err != nil {
		t.Fatal(err)
	}
	if got, _ := s.request(http.MethodGet, "/readyz", ""); got != http.StatusServiceUnavailable {
		t.Errorf("closed: %d", got)
	}
}
