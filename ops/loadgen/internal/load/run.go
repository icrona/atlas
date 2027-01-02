package load

import (
	"context"
	crand "crypto/rand"
	"errors"
	"fmt"
	"math/rand/v2"
	"sync"
	"sync/atomic"
	"time"

	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
	"google.golang.org/protobuf/proto"

	ledgerv1 "github.com/icrona/atlas/ops/loadgen/internal/gen/atlas/ledger/v1"
)

// recentSize is how many answered requests a client keeps to replay from.
const recentSize = 16

// Settings are what a run was asked to do. They are written into the report.
type Settings struct {
	Marketplaces int           `json:"marketplaces"`
	Sellers      int           `json:"sellers_per_marketplace"`
	Clients      []int         `json:"clients"`
	Duration     time.Duration `json:"-"`
	Warmup       time.Duration `json:"-"`
	// Count ends a step after this many measured operations. Zero means that the duration ends it.
	Count        int64         `json:"count"`
	Deadline     time.Duration `json:"-"`
	Retries      int           `json:"retries"`
	HotShare     float64       `json:"hot_share"`
	ReplayShare  float64       `json:"replay_share"`
	RefusalShare float64       `json:"refusal_share"`

	DurationSeconds float64 `json:"duration_seconds"`
	WarmupSeconds   float64 `json:"warmup_seconds"`
	DeadlineSeconds float64 `json:"deadline_seconds"`
}

// Validate says what is wrong with the settings.
func (s Settings) Validate() error {
	share := func(v float64) bool { return v >= 0 && v <= 1 }
	var problems []error
	if s.Marketplaces < 1 || s.Sellers < 1 {
		problems = append(problems, errors.New("at least one marketplace and one seller are needed"))
	}
	if len(s.Clients) == 0 {
		problems = append(problems, errors.New("at least one step is needed"))
	}
	for _, c := range s.Clients {
		if c < 1 {
			problems = append(problems, errors.New("a step needs at least one client"))
		}
	}
	if s.Duration <= 0 && s.Count <= 0 {
		problems = append(problems, errors.New("a duration or a count is needed"))
	}
	if s.Warmup < 0 || s.Count < 0 || s.Retries < 0 {
		problems = append(problems, errors.New("warm-up, count and retries cannot be negative"))
	}
	if s.Deadline <= 0 {
		problems = append(problems, errors.New("every call needs a deadline"))
	}
	if !share(s.HotShare) || !share(s.ReplayShare) || !share(s.RefusalShare) || s.ReplayShare+s.RefusalShare >= 1 {
		problems = append(problems, errors.New("a share is from 0 to 1, and replays and refusals together stay below 1"))
	}
	return errors.Join(problems...)
}

// Runner runs the steps of a benchmark against one ledger.
type Runner struct {
	Client   *Client
	Settings Settings
	// Locks samples the database's lock waits. Nil means that they are not recorded.
	Locks Sampler
	// Log says what the run is doing.
	Log func(format string, args ...any)
}

// Run opens the accounts, then runs one step for each number of clients. Cancelling ctx stops the run: calls in flight
// finish, and the report holds what was measured until then.
func (r *Runner) Run(ctx context.Context) (Report, error) {
	report := newReport(r.Settings)
	if err := r.Settings.Validate(); err != nil {
		return report, err
	}
	r.Log("opening accounts: %d marketplaces of %d sellers", r.Settings.Marketplaces, r.Settings.Sellers)
	book, err := openBook(ctx, r.Client, r.Settings.Marketplaces, r.Settings.Sellers)
	if err != nil {
		return report, err
	}
	run := crand.Text()[:10]
	if r.Settings.HotShare < 1 {
		r.Log("seeding the seller accounts, so that internal entries have money to move")
		if err := r.seed(ctx, book, run); err != nil {
			return report, err
		}
	}
	for i, clients := range r.Settings.Clients {
		if ctx.Err() != nil {
			break
		}
		r.Log("step %d of %d: %d clients", i+1, len(r.Settings.Clients), clients)
		report.add(r.step(ctx, book, fmt.Sprintf("lg-%s-%d", run, i), clients))
	}
	report.finish(ctx.Err() != nil)
	return report, nil
}

// seed gives every seller pending and available money.
func (r *Runner) seed(ctx context.Context, b *book, run string) error {
	m := &mix{book: b, prefix: "lg-" + run + "-seed"}
	post := func(op operation) error {
		if err := ctx.Err(); err != nil {
			return err
		}
		answer, _, err := r.Client.postEntry(ctx, op.req)
		if err == nil {
			err = checkEntry(op.req, answer)
		}
		if err != nil {
			return fmt.Errorf("seed %s: %w", op.req.GetIdempotencyKey(), err)
		}
		for _, t := range op.targets {
			b.add(t.account, t.amount)
		}
		return nil
	}
	for _, market := range b.marketplaces {
		for _, one := range market.sellers {
			if err := post(m.payin(market, one, 2*seedAmount)); err != nil {
				return err
			}
			b.take(&one.pending, seedAmount) // what the pay-in has just added
			if err := post(m.release(market, one, seedAmount, feeAmount)); err != nil {
				return err
			}
		}
	}
	return nil
}

// window is the measured part of a step.
type window struct {
	from  time.Time
	until time.Time // zero when a count ends the step
	left  atomic.Int64
	count bool
}

// begin says whether another operation may start now, and whether it is measured.
func (w *window) begin(now time.Time) (start, measured bool) {
	if !w.until.IsZero() && !now.Before(w.until) {
		return false, false
	}
	if now.Before(w.from) {
		return true, false
	}
	if w.count && w.left.Add(-1) < 0 {
		return false, false
	}
	return true, true
}

// step is a closed loop: each client sends its next operation when the one before has been answered.
func (r *Runner) step(ctx context.Context, b *book, prefix string, clients int) Step {
	start := time.Now()
	w := &window{from: start.Add(r.Settings.Warmup), count: r.Settings.Count > 0}
	w.left.Store(r.Settings.Count)
	if r.Settings.Duration > 0 {
		w.until = w.from.Add(r.Settings.Duration)
	}
	s := newStats()

	sampling, stopSampling := context.WithCancel(ctx)
	var locks *LockWaits
	var sampler sync.WaitGroup
	if r.Locks != nil {
		sampler.Go(func() { locks = sample(sampling, r.Locks, w.from, sampleEvery) })
	}

	var workers sync.WaitGroup
	for client := range clients {
		workers.Go(func() {
			worker := &worker{
				runner: r, stats: s, window: w,
				mix: &mix{
					book: b, prefix: fmt.Sprintf("%s-%d", prefix, client), hotShare: r.Settings.HotShare,
					rng: rand.New(rand.NewPCG(rand.Uint64(), rand.Uint64())), //nolint:gosec // Picks accounts.
				},
			}
			worker.loop(ctx)
		})
	}
	workers.Wait()
	end := time.Now()
	stopSampling()
	sampler.Wait()

	// A ledger that turns every call away has no wrong answer, and has not been measured either.
	if ctx.Err() == nil && s.counts.Posted == 0 {
		s.fail("no entry was posted in the measured time")
	}

	step := Step{
		Clients:     clients,
		StartedAt:   start.UTC(),
		EndedAt:     end.UTC(),
		Interrupted: ctx.Err() != nil,
		Counts:      s.counts,
		LatencyMs:   s.latency(),
		LockWaits:   locks,
		Errors:      s.errors,
		Examples:    s.examples,
	}
	if measured := end.Sub(w.from); measured > 0 {
		step.MeasuredSeconds = measured.Seconds()
		step.EntriesPerSecond = float64(s.counts.Posted) / measured.Seconds()
	}
	if s.counts.Posted > 0 {
		step.HotShare = float64(s.hot) / float64(s.counts.Posted)
		if locks != nil {
			locks.PerPostedEntryMs = locks.EstimatedSeconds * 1000 / float64(s.counts.Posted)
		}
	}
	return step
}

type answered struct {
	req    *ledgerv1.PostEntryRequest
	answer *ledgerv1.PostEntryResponse
}

type worker struct {
	runner *Runner
	mix    *mix
	stats  *stats
	window *window
	recent []answered
	next   int
}

func (w *worker) loop(ctx context.Context) {
	for ctx.Err() == nil {
		began := time.Now()
		start, measured := w.window.begin(began)
		if !start {
			return
		}
		o, retried, hot := w.operate(ctx)
		if measured {
			w.stats.record(o, time.Since(began), retried, hot)
		}
	}
}

// operate does one operation and checks its answer.
func (w *worker) operate(ctx context.Context) (outcome, int, bool) {
	settings := w.runner.Settings
	die := w.mix.rng.Float64()
	if die < settings.ReplayShare && len(w.recent) > 0 {
		o, retried := w.replay(ctx, w.recent[w.mix.rng.IntN(len(w.recent))])
		return o, retried, false
	}
	var op operation
	if die >= settings.ReplayShare && die < settings.ReplayShare+settings.RefusalShare {
		op = w.mix.overdraft()
	} else {
		op = w.mix.normal()
	}

	answer, retried, err := w.runner.Client.postEntry(ctx, op.req)
	if err != nil {
		return w.failure(op.req, err), retried, op.hot
	}
	o := posted
	if op.overdraft {
		o = refused
		err = checkRefusal(answer)
	} else {
		err = checkEntry(op.req, answer)
	}
	if err != nil {
		w.stats.fail(op.req.GetIdempotencyKey() + ": " + err.Error())
		return failed, retried, op.hot
	}
	for _, t := range op.targets {
		w.mix.book.add(t.account, t.amount)
	}
	w.keep(answered{op.req, answer})
	return o, retried, op.hot
}

// replay sends an answered request again. The first answer for a key is its answer for ever.
func (w *worker) replay(ctx context.Context, first answered) (outcome, int) {
	answer, retried, err := w.runner.Client.postEntry(ctx, first.req)
	if err != nil {
		return w.failure(first.req, err), retried
	}
	if !proto.Equal(answer, first.answer) {
		w.stats.fail(first.req.GetIdempotencyKey() + ": the replay was answered differently")
		return failed, retried
	}
	return replayed, retried
}

// failure sorts a status. A ledger that sheds load says so on purpose: that is counted, and it is not an error.
func (w *worker) failure(req *ledgerv1.PostEntryRequest, err error) outcome {
	if status.Code(err) == codes.ResourceExhausted {
		return shed
	}
	w.stats.fail(req.GetIdempotencyKey() + ": " + err.Error())
	return failed
}

func (w *worker) keep(a answered) {
	if len(w.recent) < recentSize {
		w.recent = append(w.recent, a)
		return
	}
	w.recent[w.next] = a
	w.next = (w.next + 1) % recentSize
}

// checkEntry says what is wrong with an answer that should be the entry of the request.
func checkEntry(req *ledgerv1.PostEntryRequest, answer *ledgerv1.PostEntryResponse) error {
	e := answer.GetEntry()
	switch {
	case answer.GetRefusal() != nil:
		return fmt.Errorf("refused: %s", answer.GetRefusal().GetReason())
	case e == nil:
		return errors.New("the answer has neither an entry nor a refusal")
	case e.GetId() == "":
		return errors.New("the entry has no id")
	case e.GetIdempotencyKey() != req.GetIdempotencyKey() || e.GetKind() != req.GetKind() ||
		e.GetMarketplaceId() != req.GetMarketplaceId() || e.GetReference() != req.GetReference() ||
		e.GetBankReference() != req.GetBankReference():
		return errors.New("the entry is not the one asked for")
	case len(e.GetPostings()) != len(req.GetPostings()):
		return errors.New("the entry has another number of postings")
	}
	for i, p := range e.GetPostings() {
		if !proto.Equal(p, req.GetPostings()[i]) {
			return fmt.Errorf("posting %d of the entry differs from the request", i+1)
		}
	}
	return nil
}

func checkRefusal(answer *ledgerv1.PostEntryResponse) error {
	if answer.GetRefusal().GetReason() != ledgerv1.RefusalReason_REFUSAL_REASON_INSUFFICIENT_FUNDS {
		return errors.New("an overdraft was not refused for lack of funds")
	}
	return nil
}
