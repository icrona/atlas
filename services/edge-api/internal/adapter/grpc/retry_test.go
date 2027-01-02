package grpcadapter

import (
	"context"
	"errors"
	"net"
	"sync"
	"testing"
	"time"

	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"

	"github.com/icrona/atlas/services/edge-api/internal/app"
	ledgerv1 "github.com/icrona/atlas/services/edge-api/internal/gen/atlas/ledger/v1"
)

// attempt is what the ledger saw of one call.
type attempt struct {
	token    string
	deadline time.Time
}

// scripted answers with the codes it is given, in order, and then with the last one again. No code means success.
type scripted struct {
	ledgerv1.UnimplementedLedgerServiceServer
	mu       sync.Mutex
	answers  []codes.Code
	attempts []attempt
}

func (s *scripted) GetBalance(ctx context.Context, _ *ledgerv1.GetBalanceRequest) (
	*ledgerv1.GetBalanceResponse, error,
) {
	s.mu.Lock()
	defer s.mu.Unlock()
	md, _ := metadata.FromIncomingContext(ctx)
	deadline, _ := ctx.Deadline()
	seen := attempt{deadline: deadline}
	if values := md.Get("authorization"); len(values) == 1 {
		seen.token = values[0]
	}
	s.attempts = append(s.attempts, seen)

	code := codes.OK
	if len(s.answers) > 0 {
		code = s.answers[0]
		if len(s.answers) > 1 {
			s.answers = s.answers[1:]
		}
	}
	if code != codes.OK {
		return nil, status.Error(code, "scripted")
	}
	return &ledgerv1.GetBalanceResponse{Balance: &ledgerv1.Money{Currency: "SGD"}}, nil
}

func (s *scripted) script(answers ...codes.Code) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.answers, s.attempts = answers, nil
}

func (s *scripted) seen() []attempt {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]attempt(nil), s.attempts...)
}

// connect starts the scripted ledger and a client whose clock the test moves.
func connect(t *testing.T) (*scripted, *Ledger, *time.Time) {
	t.Helper()
	l, err := (&net.ListenConfig{}).Listen(context.Background(), "tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	fake := &scripted{}
	server := grpc.NewServer()
	ledgerv1.RegisterLedgerServiceServer(server, fake)
	go func() { _ = server.Serve(l) }()
	t.Cleanup(server.Stop)
	ledger, err := Dial(l.Addr().String(), testKey)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = ledger.Close() })
	clock := time.Unix(1_800_000_000, 0)
	now := func() time.Time { return clock }
	ledger.now, ledger.budget.now = now, now
	return fake, ledger, &clock
}

func TestACallAnsweredUnavailableIsTriedOnceMore(t *testing.T) {
	fake, ledger, _ := connect(t)
	fake.script(codes.Unavailable, codes.OK)

	if err := balance(ledger); err != nil {
		t.Fatal(err)
	}

	if got := len(fake.seen()); got != 2 {
		t.Errorf("%d attempts", got)
	}
}

func TestThereIsNoSecondRetry(t *testing.T) {
	fake, ledger, _ := connect(t)
	fake.script(codes.Unavailable)

	if err := balance(ledger); !errors.Is(err, app.ErrUnavailable) {
		t.Fatal(err)
	}

	if got := len(fake.seen()); got != 2 {
		t.Errorf("%d attempts", got)
	}
}

func TestNoOtherAnswerIsRetried(t *testing.T) {
	fake, ledger, _ := connect(t)
	for _, code := range []codes.Code{
		codes.ResourceExhausted, codes.Aborted, codes.Internal, codes.DeadlineExceeded, codes.NotFound,
		codes.InvalidArgument, codes.Unauthenticated, codes.PermissionDenied, codes.Unknown,
	} {
		fake.script(code)

		if err := balance(ledger); err == nil {
			t.Fatalf("%s: no error", code)
		}

		if got := len(fake.seen()); got != 1 {
			t.Errorf("%s: %d attempts", code, got)
		}
	}
}

// retriesOf makes calls that are all answered "unavailable" and counts the retries among them.
func retriesOf(fake *scripted, ledger *Ledger, calls int) int {
	fake.script(codes.Unavailable)
	for range calls {
		_ = balance(ledger)
	}
	return len(fake.seen()) - calls
}

func TestAQuietClientMayRetryThreeCalls(t *testing.T) {
	fake, ledger, _ := connect(t)

	if got := retriesOf(fake, ledger, 10); got != 3 {
		t.Errorf("%d retries", got)
	}
}

func TestABusyClientMayRetryATenthOfItsCalls(t *testing.T) {
	fake, ledger, _ := connect(t)

	if got := retriesOf(fake, ledger, 100); got != 10 {
		t.Errorf("%d retries", got)
	}
}

func TestTheBudgetLooksAtTheLastTenSeconds(t *testing.T) {
	fake, ledger, clock := connect(t)
	retriesOf(fake, ledger, 3)
	*clock = clock.Add(budgetWindow - time.Second)
	if got := retriesOf(fake, ledger, 1); got != 0 {
		t.Fatalf("%d retries while the budget is used up", got)
	}

	*clock = clock.Add(time.Second)

	if got := retriesOf(fake, ledger, 1); got != 1 {
		t.Errorf("%d retries after the window passed", got)
	}
}

func TestEveryAttemptHasATokenOfItsOwnAndTheSameDeadline(t *testing.T) {
	fake, ledger, clock := connect(t)
	// A second later at each signature, so that a token that is sent again shows.
	ledger.now = func() time.Time { *clock = clock.Add(time.Second); return *clock }
	fake.script(codes.Unavailable, codes.OK)

	if err := balance(ledger); err != nil {
		t.Fatal(err)
	}

	got := fake.seen()
	if len(got) != 2 {
		t.Fatalf("%d attempts", len(got))
	}
	if got[0].token == "" || got[1].token == "" || got[0].token == got[1].token {
		t.Errorf("tokens %q and %q", got[0].token, got[1].token)
	}
	// The wire carries the time that is left, so the server's two figures differ by a little.
	if apart := got[1].deadline.Sub(got[0].deadline).Abs(); got[0].deadline.IsZero() || apart > 50*time.Millisecond {
		t.Errorf("the deadlines are %v apart", apart)
	}
}

func TestThereIsNoRetryWithoutTimeForIt(t *testing.T) {
	ctx, cancel := context.WithDeadline(context.Background(), time.Now())
	defer cancel()

	if pause(ctx) {
		t.Error("a retry after the deadline")
	}
}
