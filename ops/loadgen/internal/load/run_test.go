package load

import (
	"context"
	"encoding/json"
	"strings"
	"testing"
	"time"

	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
	"google.golang.org/protobuf/proto"

	ledgerv1 "github.com/icrona/atlas/ops/loadgen/internal/gen/atlas/ledger/v1"
)

func settings(count int64) Settings {
	return Settings{
		Marketplaces: 2, Sellers: 3, Clients: []int{4}, Count: count, Deadline: 2 * time.Second, Retries: 2,
		HotShare: 1,
	}
}

// run runs the settings against the fake and returns the report.
func run(t *testing.T, f *fake, s Settings) Report {
	t.Helper()
	runner := &Runner{Client: serve(t, f, s.Retries), Settings: s, Log: t.Logf}
	report, err := runner.Run(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	return report
}

func posts(f *fake) []seen {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]seen(nil), f.posts...)
}

func unavailable() error { return status.Error(codes.Unavailable, "away") }

func TestByDefaultEveryEntryIsAPayInWithABankReferenceOfItsOwn(t *testing.T) {
	f := newFake()

	report := run(t, f, settings(200))

	if !report.OK || report.Steps[0].Counts.Posted != 200 || report.Steps[0].HotShare != 1 {
		t.Fatalf("%+v", report.Steps[0])
	}
	references := map[string]bool{}
	for _, p := range posts(f) {
		if p.req.GetKind() != "payin" || p.req.GetPostings()[0].GetAccountId() != bankSafeguardings ||
			p.req.GetIdempotencyKey() != "payin:"+p.req.GetBankReference() || references[p.req.GetBankReference()] {
			t.Fatalf("not a pay-in of its own: %v", p.req)
		}
		references[p.req.GetBankReference()] = true
	}
}

func TestTheMixFollowsTheShares(t *testing.T) {
	f := newFake()
	s := settings(2000)
	s.HotShare, s.ReplayShare, s.RefusalShare = 0.4, 0.2, 0.1

	report := run(t, f, s)

	step := report.Steps[0]
	if !report.OK || step.Counts.Failed != 0 {
		t.Fatalf("%+v %v", step.Counts, step.Examples)
	}
	near := func(name string, got, want float64) {
		if got < want-0.05 || got > want+0.05 {
			t.Errorf("%s: %.3f, want about %.2f", name, got, want)
		}
	}
	near("hot", step.HotShare, 0.4)
	near("replays", float64(step.Counts.Replayed)/2000, 0.2)
	near("refusals", float64(step.Counts.Refused)/2000, 0.1)
	kinds := map[string]int{}
	for _, p := range posts(f) {
		kinds[p.req.GetKind()]++
	}
	for _, kind := range []string{"payin", "release", "payout-reserve", "payout-settle"} {
		if kinds[kind] == 0 {
			t.Errorf("no %s in %v", kind, kinds)
		}
	}
}

func TestAReplaySendsTheSameKeyAndBody(t *testing.T) {
	f := newFake()
	s := settings(100)
	s.ReplayShare = 0.5

	report := run(t, f, s)

	first := map[string]*ledgerv1.PostEntryRequest{}
	repeats := 0
	for _, p := range posts(f) {
		before, ok := first[p.req.GetIdempotencyKey()]
		if !ok {
			first[p.req.GetIdempotencyKey()] = p.req
			continue
		}
		repeats++
		if !proto.Equal(before, p.req) {
			t.Fatalf("another body for one key: %v, then %v", before, p.req)
		}
	}
	if !report.OK || repeats == 0 || int64(repeats) != report.Steps[0].Counts.Replayed {
		t.Fatalf("%d repeats, %+v", repeats, report.Steps[0])
	}
}

func TestAReplayThatIsAnsweredDifferentlyFailsTheRun(t *testing.T) {
	f := newFake()
	f.tamper = func(repeat bool, answer *ledgerv1.PostEntryResponse) {
		if repeat {
			answer.GetEntry().Id = "another"
		}
	}
	s := settings(100)
	s.ReplayShare = 0.5

	report := run(t, f, s)

	if report.OK || report.Errors == 0 || !strings.Contains(report.Steps[0].Examples[0], "replay") {
		t.Fatalf("%+v", report.Steps[0])
	}
}

func TestAWrongAnswerFailsTheRun(t *testing.T) {
	for name, tamper := range map[string]func(bool, *ledgerv1.PostEntryResponse){
		"another amount": func(_ bool, a *ledgerv1.PostEntryResponse) {
			a.GetEntry().GetPostings()[0].GetAmount().AmountMinor++
		},
		"a refusal nobody earned": func(_ bool, a *ledgerv1.PostEntryResponse) {
			a.Answer = &ledgerv1.PostEntryResponse_Refusal{Refusal: &ledgerv1.Refusal{
				Reason: ledgerv1.RefusalReason_REFUSAL_REASON_INSUFFICIENT_FUNDS,
			}}
		},
		"no answer": func(_ bool, a *ledgerv1.PostEntryResponse) { a.Answer = nil },
	} {
		t.Run(name, func(t *testing.T) {
			f := newFake()
			f.tamper = tamper

			report := run(t, f, settings(5))

			if report.OK || report.Steps[0].Counts.Failed != 5 {
				t.Fatalf("%+v", report.Steps[0])
			}
		})
	}
}

func TestAnOverdraftThatIsAcceptedFailsTheRun(t *testing.T) {
	f := newFake()
	f.tamper = func(_ bool, a *ledgerv1.PostEntryResponse) {
		if a.GetRefusal() != nil {
			a.Answer = &ledgerv1.PostEntryResponse_Entry{Entry: &ledgerv1.Entry{Id: "x"}}
		}
	}
	s := settings(100)
	s.RefusalShare = 0.5

	if report := run(t, f, s); report.OK {
		t.Fatalf("%+v", report.Steps[0])
	}
}

func TestARetryUsesTheSameKeyAndAFreshToken(t *testing.T) {
	f := newFake()
	f.before = func(n int, _ *ledgerv1.PostEntryRequest) error {
		if n == 1 {
			time.Sleep(1100 * time.Millisecond) // a token says its time in whole seconds
			return unavailable()
		}
		return nil
	}
	s := settings(1)
	s.Clients = []int{1}

	report := run(t, f, s)

	calls := posts(f)
	if !report.OK || len(calls) != 2 || report.Steps[0].Counts.Retried != 1 || report.Steps[0].Counts.Posted != 1 {
		t.Fatalf("%d attempts, %+v", len(calls), report.Steps[0])
	}
	if !proto.Equal(calls[0].req, calls[1].req) {
		t.Error("the retry sent another request")
	}
	if calls[0].token == calls[1].token || calls[1].claims.IssuedAt <= calls[0].claims.IssuedAt {
		t.Error("the retry did not sign a new token")
	}
}

func TestRetriesAreBounded(t *testing.T) {
	f := newFake()
	f.before = func(int, *ledgerv1.PostEntryRequest) error { return unavailable() }
	s := settings(3)
	s.Clients = []int{1}

	report := run(t, f, s)

	step := report.Steps[0]
	if report.OK || len(posts(f)) != 9 || step.Counts.Failed != 3 || step.Counts.Retried != 6 {
		t.Fatalf("%d attempts, %+v", len(posts(f)), step.Counts)
	}
}

func TestOnlyUnavailableIsRetriedAndSheddingIsNotAnError(t *testing.T) {
	for _, test := range []struct {
		code         codes.Code
		shed, failed int64
		ok           bool
	}{
		{codes.ResourceExhausted, 1, 0, true},
		{codes.Aborted, 0, 1, false},
		{codes.DeadlineExceeded, 0, 1, false},
		{codes.Internal, 0, 1, false},
	} {
		t.Run(test.code.String(), func(t *testing.T) {
			f := newFake()
			f.before = func(n int, _ *ledgerv1.PostEntryRequest) error {
				if n == 1 {
					return status.Error(test.code, "no")
				}
				return nil
			}
			s := settings(3)
			s.Clients = []int{1}

			report := run(t, f, s)

			c := report.Steps[0].Counts
			if len(posts(f)) != 3 || c.Retried != 0 || c.Shed != test.shed || c.Failed != test.failed ||
				report.OK != test.ok || report.Steps[0].LatencyMs.Samples != 2 {
				t.Fatalf("%d attempts, %+v", len(posts(f)), report.Steps[0])
			}
		})
	}
}

func TestAStepThatPostsNothingFails(t *testing.T) {
	f := newFake()
	f.before = func(int, *ledgerv1.PostEntryRequest) error { return status.Error(codes.ResourceExhausted, "full") }

	if report := run(t, f, settings(5)); report.OK {
		t.Fatalf("%+v", report.Steps[0])
	}
}

func TestACallHasADeadline(t *testing.T) {
	f := newFake()
	release := make(chan struct{})
	t.Cleanup(func() { close(release) })
	f.before = func(n int, _ *ledgerv1.PostEntryRequest) error {
		if n == 1 {
			f.mu.Unlock()
			<-release
			f.mu.Lock()
		}
		return nil
	}
	s := settings(1)
	s.Clients = []int{1}
	client := serve(t, f, 0)
	client.deadline = 200 * time.Millisecond

	report, err := (&Runner{Client: client, Settings: s, Log: t.Logf}).Run(context.Background())

	if err != nil || report.OK || !strings.Contains(report.Steps[0].Examples[0], "DeadlineExceeded") {
		t.Fatal(err, report.Steps)
	}
}

func TestStoppingLetsTheCallInFlightFinishAndGivesThePartialResult(t *testing.T) {
	f := newFake()
	ctx, stop := context.WithCancel(context.Background())
	defer stop()
	f.before = func(n int, _ *ledgerv1.PostEntryRequest) error {
		if n == 20 {
			stop()
			time.Sleep(50 * time.Millisecond)
		}
		return nil
	}
	s := settings(0)
	s.Clients, s.Duration = []int{1, 8}, time.Hour

	report, err := (&Runner{Client: serve(t, f, 0), Settings: s, Log: t.Logf}).Run(ctx)

	if err != nil || !report.OK || !report.Interrupted || len(report.Steps) != 1 {
		t.Fatal(err, report)
	}
	if step := report.Steps[0]; !step.Interrupted || step.Counts.Posted != 20 || step.Counts.Failed != 0 {
		t.Fatalf("%+v", step)
	}
}

func TestTheWarmUpIsNotMeasured(t *testing.T) {
	f := newFake()
	s := settings(0)
	s.Clients, s.Warmup, s.Duration = []int{2}, 300*time.Millisecond, 300*time.Millisecond

	report := run(t, f, s)

	step := report.Steps[0]
	if int64(len(posts(f))) <= step.Counts.Posted || step.MeasuredSeconds < 0.3 || step.MeasuredSeconds > 1.5 {
		t.Fatalf("%d calls, %+v", len(posts(f)), step)
	}
}

func TestEveryTokenIsOfPaymentsAsAServiceForTheMarketplaceOfItsCall(t *testing.T) {
	f := newFake()
	s := settings(30)
	s.HotShare = 0.5

	report := run(t, f, s)

	if !report.OK {
		t.Fatal(report.Steps[0].Examples)
	}
	markets := map[string]bool{}
	for _, c := range append(posts(f), f.opens...) {
		got := c.claims
		if got.Issuer != "payments" || got.Role != "service" || got.Audience != "ledger" || got.Subject == "" ||
			got.Scope != "" || got.MarketplaceID == "" || got.ExpiresAt-got.IssuedAt != 60 ||
			time.Since(time.Unix(got.IssuedAt, 0)) > time.Minute {
			t.Fatalf("%+v", got)
		}
		if c.req != nil && c.req.GetMarketplaceId() != got.MarketplaceID {
			t.Fatalf("a token of another marketplace: %+v", got)
		}
		markets[got.MarketplaceID] = true
	}
	if len(markets) != 2 {
		t.Errorf("marketplaces %v", markets)
	}
}

func TestACallWithoutAMarketplaceHasThePlatformScope(t *testing.T) {
	f := newFake()
	client := serve(t, f, 0)
	// No entry of the mix is without a marketplace, so the client is called directly.
	_, _, _ = client.postEntry(context.Background(), &ledgerv1.PostEntryRequest{IdempotencyKey: "unmatched:x"})

	got := posts(f)[0].claims
	if got.Scope != "platform" || got.MarketplaceID != "" || got.Issuer != "payments" {
		t.Fatalf("%+v", got)
	}
}

func TestASecondRunUsesTheAccountsOfTheFirst(t *testing.T) {
	f := newFake()
	run(t, f, settings(1))
	opened := len(f.opened)

	run(t, f, settings(1))

	// Two accounts of each marketplace and two of each seller.
	if opened != 2*2+2*3*2 || len(f.opened) != opened {
		t.Fatalf("%d, then %d", opened, len(f.opened))
	}
}

func TestTheJSONNamesAreStable(t *testing.T) {
	report := run(t, newFake(), settings(5))
	report.LedgerAddress = "ledger:9090"

	raw, err := json.Marshal(report)
	if err != nil {
		t.Fatal(err)
	}
	var body map[string]any
	if err := json.Unmarshal(raw, &body); err != nil {
		t.Fatal(err)
	}
	step := body["steps"].([]any)[0].(map[string]any)
	for name, object := range map[string]map[string]any{
		"tool go_version platform cpus ledger_address started_at ended_at settings method balance_check steps errors interrupted ok":                       body,
		"marketplaces sellers_per_marketplace clients count retries hot_share replay_share refusal_share duration_seconds warmup_seconds deadline_seconds": body["settings"].(map[string]any),
		"clients started_at ended_at interrupted measured_seconds entries_per_second counts hot_share_of_posted latency_ms lock_waits errors":              step,
		"posted replayed refused retried shed failed": step["counts"].(map[string]any),
		"samples p50 p90 p99 p999 max":                step["latency_ms"].(map[string]any),
	} {
		wanted := strings.Fields(name)
		if len(object) != len(wanted) {
			t.Errorf("%v has other names than %q", object, name)
		}
		for _, field := range wanted {
			if _, ok := object[field]; !ok {
				t.Errorf("no %s", field)
			}
		}
	}
	var text strings.Builder
	if err := report.WriteText(&text); err != nil || !strings.Contains(text.String(), "coordinated omission") {
		t.Error(err, text.String())
	}
}
