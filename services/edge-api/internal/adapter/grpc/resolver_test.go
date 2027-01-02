package grpcadapter

import (
	"context"
	"errors"
	"net"
	"net/url"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"google.golang.org/grpc"
	"google.golang.org/grpc/resolver"

	"github.com/icrona/atlas/services/edge-api/internal/app"
	ledgerv1 "github.com/icrona/atlas/services/edge-api/internal/gen/atlas/ledger/v1"
)

type ledgerServer struct {
	ledgerv1.UnimplementedLedgerServiceServer
}

func (ledgerServer) GetBalance(context.Context, *ledgerv1.GetBalanceRequest) (*ledgerv1.GetBalanceResponse, error) {
	return &ledgerv1.GetBalanceResponse{Balance: &ledgerv1.Money{Currency: "SGD"}}, nil
}

// startLedger serves on the loopback address and returns the port.
func startLedger(t *testing.T) string {
	t.Helper()
	l, err := (&net.ListenConfig{}).Listen(context.Background(), "tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	server := grpc.NewServer()
	ledgerv1.RegisterLedgerServiceServer(server, ledgerServer{})
	go func() { _ = server.Serve(l) }()
	t.Cleanup(server.Stop)
	_, port, err := net.SplitHostPort(l.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	return port
}

func balance(ledger *Ledger) error {
	ctx, cancel := context.WithTimeout(context.Background(), app.RequestDeadline)
	defer cancel()
	_, err := ledger.Balance(ctx, "00000000-0000-7000-8000-000000000001")
	return err
}

// The name does not resolve for longer than gRPC's own resolver would take to start waiting many seconds.
func TestTheLedgerIsFoundSoonAfterALongOutage(t *testing.T) {
	port := startLedger(t)
	var up atomic.Bool
	ledger, err := dial("ledger:"+port, testKey, func(_ context.Context, host string) ([]string, error) {
		if host != "ledger" || !up.Load() {
			return nil, errors.New("no such host")
		}
		return []string{"127.0.0.1"}, nil
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = ledger.Close() })

	for outage := time.Now().Add(10 * time.Second); time.Now().Before(outage); time.Sleep(500 * time.Millisecond) {
		began := time.Now()
		if err := balance(ledger); !errors.Is(err, app.ErrUnavailable) {
			t.Fatalf("during the outage: %v", err)
		}
		if took := time.Since(began); took >= app.RequestDeadline {
			t.Fatalf("an answer during the outage took %v", took)
		}
	}

	up.Store(true)
	recovered := time.Now()
	for balance(ledger) != nil {
		if time.Since(recovered) > 3*time.Second {
			t.Fatalf("still failing: %v", balance(ledger))
		}
		time.Sleep(50 * time.Millisecond)
	}
}

// recorder is what the resolver tells gRPC.
type recorder struct {
	resolver.ClientConn
	mu     sync.Mutex
	states []resolver.State
	errs   int
}

func (r *recorder) UpdateState(s resolver.State) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.states = append(r.states, s)
	return nil
}

func (r *recorder) ReportError(error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.errs++
}

func TestTheResolverKeepsTheLastListAndLimitsResolveNow(t *testing.T) {
	var lookups atomic.Int32
	cc := &recorder{}
	builder := resolverBuilder{lookup: func(context.Context, string) ([]string, error) {
		if lookups.Add(1) == 1 {
			return []string{"10.0.0.1", "fd00::2"}, nil
		}
		return nil, errors.New("no such host")
	}}
	r, err := builder.Build(resolver.Target{URL: *mustParse(t, scheme+":///ledger:9090")}, cc, resolver.BuildOptions{})
	if err != nil {
		t.Fatal(err)
	}

	began := time.Now()
	for time.Since(began) < 1200*time.Millisecond {
		r.ResolveNow(resolver.ResolveNowOptions{})
		time.Sleep(10 * time.Millisecond)
	}
	r.Close()
	after := lookups.Load()
	r.ResolveNow(resolver.ResolveNowOptions{})
	time.Sleep(700 * time.Millisecond)

	// Asked for all the time, a lookup runs every 500 ms: sooner than the interval, and no sooner than the gap.
	if after < 2 || after > 3 {
		t.Errorf("%d lookups in 1.2 s", after)
	}
	if lookups.Load() != after {
		t.Error("a lookup after Close")
	}
	cc.mu.Lock()
	defer cc.mu.Unlock()
	if cc.errs != 0 || len(cc.states) != 1 {
		t.Fatalf("%d errors, states %v", cc.errs, cc.states)
	}
	got := cc.states[0].Addresses
	if len(got) != 2 || got[0].Addr != "10.0.0.1:9090" || got[1].Addr != "[fd00::2]:9090" {
		t.Errorf("addresses %v", got)
	}
}

func mustParse(t *testing.T, raw string) *url.URL {
	t.Helper()
	u, err := url.Parse(raw)
	if err != nil {
		t.Fatal(err)
	}
	return u
}
