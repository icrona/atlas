package main

import (
	"context"
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"os"
	"strings"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"

	"github.com/icrona/atlas/services/edge-api/internal/config"
	ledgerv1 "github.com/icrona/atlas/services/edge-api/internal/gen/atlas/ledger/v1"
)

const (
	knownID   = "00000000-0000-7000-8000-000000000001"
	unknownID = "00000000-0000-7000-8000-0000000000ff"
)

// ledgerServer is a LedgerService on a local port. When gate is set, a call waits for it or for its deadline.
type ledgerServer struct {
	ledgerv1.UnimplementedLedgerServiceServer
	gate    chan struct{}
	arrived chan struct{}
	// seen, when set, looks at the context of each call.
	seen func(context.Context)
	// refuse, when set, is the status of every call.
	refuse codes.Code
}

func (s *ledgerServer) GetBalance(ctx context.Context, req *ledgerv1.GetBalanceRequest) (
	*ledgerv1.GetBalanceResponse, error,
) {
	if s.seen != nil {
		s.seen(ctx)
	}
	if s.refuse != codes.OK {
		return nil, status.Error(s.refuse, "refused")
	}
	if err := checkToken(ctx); err != nil {
		return nil, status.Error(codes.Unauthenticated, err.Error())
	}
	if s.gate != nil {
		s.arrived <- struct{}{}
		select {
		case <-s.gate:
		case <-ctx.Done():
			return nil, status.FromContextError(ctx.Err()).Err()
		}
	}
	if req.GetAccountId() != knownID {
		return nil, status.Error(codes.NotFound, "no such account")
	}
	return &ledgerv1.GetBalanceResponse{
		AccountId: knownID,
		Type:      "BANK_SAFEGUARDING",
		Balance:   &ledgerv1.Money{AmountMinor: 0, Currency: "SGD"},
	}, nil
}

var publicKey, privateKey, _ = ed25519.GenerateKey(nil)

// checkToken wants one bearer token, signed with the key edge-api was given. What the claims must say is tested where
// they are written, and by the ledger.
func checkToken(ctx context.Context) error {
	md, _ := metadata.FromIncomingContext(ctx)
	values := md.Get("authorization")
	if len(values) != 1 {
		return fmt.Errorf("%d authorization values", len(values))
	}
	token, bearer := strings.CutPrefix(values[0], "Bearer ")
	parts := strings.Split(token, ".")
	if !bearer || len(parts) != 3 {
		return errors.New("no bearer token")
	}
	signature, err := base64.RawURLEncoding.DecodeString(parts[2])
	if err != nil || !ed25519.Verify(publicKey, []byte(parts[0]+"."+parts[1]), signature) {
		return errors.New("bad signature")
	}
	return nil
}

func listener(t *testing.T) net.Listener {
	t.Helper()
	l, err := (&net.ListenConfig{}).Listen(context.Background(), "tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	return l
}

func startLedger(t *testing.T, ledger *ledgerServer) (*grpc.Server, string) {
	t.Helper()
	l := listener(t)
	server := grpc.NewServer()
	ledgerv1.RegisterLedgerServiceServer(server, ledger)
	go func() { _ = server.Serve(l) }()
	t.Cleanup(server.Stop)
	return server, l.Addr().String()
}

type instance struct {
	api, ops string
	done     chan error
}

// start runs edge-api in the ci profile on free ports until ctx ends or the test does.
func start(ctx context.Context, t *testing.T, ledgerAddr string) instance {
	t.Helper()
	return startProfile(ctx, t, config.CI, ledgerAddr)
}

func startProfile(ctx context.Context, t *testing.T, profile config.Profile, ledgerAddr string) instance {
	t.Helper()
	ctx, cancel := context.WithCancel(ctx)
	apiListener, opsListener := listener(t), listener(t)
	in := instance{
		api:  "http://" + apiListener.Addr().String(),
		ops:  "http://" + opsListener.Addr().String(),
		done: make(chan error, 1),
	}
	cfg := config.Config{Profile: profile, LedgerAddr: ledgerAddr, TokenKey: privateKey}
	logger := slog.New(slog.NewJSONHandler(io.Discard, nil))
	finished := make(chan struct{})
	go func() {
		defer close(finished)
		in.done <- run(ctx, cfg, logger, apiListener, opsListener)
	}()
	t.Cleanup(func() {
		cancel()
		<-finished
	})
	return in
}

type answer struct {
	status     int
	retryAfter string
	body       map[string]any
	err        error
}

func get(url string) answer {
	// A new connection each time, so that "stops accepting" can be seen.
	client := &http.Client{Timeout: 10 * time.Second, Transport: &http.Transport{DisableKeepAlives: true}}
	req, err := http.NewRequestWithContext(context.Background(), http.MethodGet, url, nil)
	if err != nil {
		return answer{err: err}
	}
	res, err := client.Do(req)
	if err != nil {
		return answer{err: err}
	}
	defer func() { _ = res.Body.Close() }()
	a := answer{status: res.StatusCode, retryAfter: res.Header.Get("Retry-After")}
	raw, err := io.ReadAll(res.Body)
	if err == nil && len(raw) > 0 {
		err = json.Unmarshal(raw, &a.body)
	}
	a.err = err
	return a
}

func balanceURL(in instance, id string) string {
	return in.api + "/dev/v1/accounts/" + id + "/balance"
}

func TestBalanceOverGRPC(t *testing.T) {
	_, addr := startLedger(t, &ledgerServer{})
	in := start(context.Background(), t, addr)

	found := get(balanceURL(in, knownID))
	balance, _ := found.body["balance"].(map[string]any)
	if found.status != 200 || found.body["type"] != "BANK_SAFEGUARDING" ||
		balance["amount"] != float64(0) || balance["currency"] != "SGD" {
		t.Fatalf("known account: %+v", found)
	}

	missing := get(balanceURL(in, unknownID))
	if missing.status != 404 || missing.body["code"] != "NOT_FOUND" {
		t.Fatalf("unknown account: %+v", missing)
	}
}

// Milestone 3a-1, slice 1, acceptance test 41.
func TestM3a1Slice1Acceptance41ResourceExhaustedIsOverloadedWithRetryAfterAndNotRetried(t *testing.T) {
	var calls atomic.Int32
	_, addr := startLedger(t, &ledgerServer{
		refuse: codes.ResourceExhausted,
		seen:   func(context.Context) { calls.Add(1) },
	})
	in := start(context.Background(), t, addr)

	got := get(balanceURL(in, knownID))

	if got.status != 503 || got.body["code"] != "OVERLOADED" || got.retryAfter != "1" {
		t.Fatalf("%+v", got)
	}
	if n := calls.Load(); n != 1 {
		t.Errorf("%d calls to the ledger", n)
	}
}

// Acceptance test 8, through the wiring: the profile reaches the routes.
func TestTheDevRouteIsNotThereInTheKindProfile(t *testing.T) {
	var calls atomic.Int32
	_, addr := startLedger(t, &ledgerServer{seen: func(context.Context) { calls.Add(1) }})
	in := startProfile(context.Background(), t, config.Kind, addr)

	got := get(balanceURL(in, knownID))

	if got.status != 404 || got.body["code"] != "NOT_FOUND" {
		t.Fatalf("got %+v", got)
	}
	if calls.Load() != 0 {
		t.Error("the ledger was called")
	}
}

// Acceptance test 4, a ledger that does not answer.
func TestASlowLedgerAnswers504WithinFourSeconds(t *testing.T) {
	_, addr := startLedger(t, &ledgerServer{gate: make(chan struct{}), arrived: make(chan struct{}, 1)})
	in := start(context.Background(), t, addr)

	began := time.Now()
	got := get(balanceURL(in, knownID))

	if took := time.Since(began); took >= 4*time.Second {
		t.Errorf("took %v", took)
	}
	if got.status != 504 || got.body["code"] != "DEADLINE_EXCEEDED" {
		t.Fatalf("got %+v", got)
	}
}

// Acceptance test 4, a ledger that is stopped.
func TestAStoppedLedgerAnswers503WithinFourSeconds(t *testing.T) {
	stopped := listener(t)
	neverStarted := stopped.Addr().String()
	if err := stopped.Close(); err != nil {
		t.Fatal(err)
	}
	server, wasRunning := startLedger(t, &ledgerServer{})

	for name, addr := range map[string]string{"never started": neverStarted, "stopped": wasRunning} {
		t.Run(name, func(t *testing.T) {
			in := start(context.Background(), t, addr)
			if name == "stopped" {
				if got := get(balanceURL(in, knownID)); got.status != 200 {
					t.Fatalf("before the stop: %+v", got)
				}
				server.Stop()
			}

			began := time.Now()
			got := get(balanceURL(in, knownID))

			if took := time.Since(began); took >= 4*time.Second {
				t.Errorf("took %v", took)
			}
			if got.status != 503 || got.body["code"] != "UNAVAILABLE" || got.retryAfter == "" {
				t.Fatalf("got %+v", got)
			}
		})
	}
}

// Acceptance test 7.
func TestARequestInFlightAtSIGTERMStillGetsItsAnswer(t *testing.T) {
	ledger := &ledgerServer{gate: make(chan struct{}), arrived: make(chan struct{}, 1)}
	_, addr := startLedger(t, ledger)
	ctx, stop := signalContext(context.Background())
	defer stop()
	in := start(ctx, t, addr)

	inFlight := make(chan answer, 1)
	go func() { inFlight <- get(balanceURL(in, knownID)) }()
	<-ledger.arrived

	if err := syscall.Kill(os.Getpid(), syscall.SIGTERM); err != nil {
		t.Fatal(err)
	}

	eventually(t, "/readyz fails", func() bool { return get(in.ops+"/readyz").status == 503 })
	eventually(t, "the API port refuses", func() bool { return get(in.api+"/").err != nil })
	if got := get(in.ops + "/livez"); got.status != 200 {
		t.Errorf("/livez while stopping: %+v", got)
	}
	select {
	case err := <-in.done:
		t.Fatalf("stopped with a request in flight: %v", err)
	default:
	}

	close(ledger.gate)

	if got := <-inFlight; got.status != 200 {
		t.Fatalf("the request in flight got %+v", got)
	}
	select {
	case err := <-in.done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("did not stop")
	}
}

func eventually(t *testing.T, what string, condition func() bool) {
	t.Helper()
	for deadline := time.Now().Add(2 * time.Second); !condition(); time.Sleep(10 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatalf("never: %s", what)
		}
	}
}

func TestHealthcheck(t *testing.T) {
	_, addr := startLedger(t, &ledgerServer{})
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	in := start(ctx, t, addr)
	_, port, err := net.SplitHostPort(in.ops[len("http://"):])
	if err != nil {
		t.Fatal(err)
	}

	eventually(t, "ready", func() bool { return healthcheck(":"+port) == nil })
	cancel()
	if err := <-in.done; err != nil {
		t.Fatal(err)
	}
	if healthcheck(":"+port) == nil {
		t.Fatal("ready after the stop")
	}
}
