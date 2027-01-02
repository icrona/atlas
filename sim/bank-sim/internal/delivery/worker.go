// Package delivery sends the queued notifications to Atlas until each one is acknowledged.
package delivery

import (
	"bytes"
	"context"
	"io"
	"log/slog"
	"net/http"
	"sync"
	"sync/atomic"
	"time"

	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/attribute"
	"go.opentelemetry.io/otel/codes"
	"go.opentelemetry.io/otel/metric"
	"go.opentelemetry.io/otel/propagation"
	"go.opentelemetry.io/otel/trace"

	"github.com/icrona/atlas/sim/bank-sim/internal/store"
)

const (
	firstWait   = time.Second
	longestWait = time.Minute
	// loudAttempts is the number of attempts after which the wait no longer grows. Only these are logged, so that a
	// receiver that is away for hours does not fill the log.
	loudAttempts = 7

	scope = "github.com/icrona/atlas/sim/bank-sim/internal/delivery"
)

// Wait is the time between a failed attempt and the next: 1 s, doubling to 60 s. There is no jitter: the brief fixes
// the times, and there is one bank.
func Wait(attempts int) time.Duration {
	wait := firstWait
	for i := 1; i < attempts && wait < longestWait; i++ {
		wait *= 2
	}
	return min(wait, longestWait)
}

// Config is what a worker needs. Every field is required.
type Config struct {
	Store  *store.Store
	URL    string
	Secret string
	Logger *slog.Logger
	// Now is the clock of the timestamps and of the waits.
	Now func() time.Time
	// AttemptTimeout is the deadline of one attempt.
	AttemptTimeout time.Duration
	// Retries is how many repeated attempts may run at once.
	Retries int
	// Poll is how often the queue is read when there was nothing to do.
	Poll time.Duration
}

// Worker sends notifications. First attempts are made one at a time, in queue order, so that the order the bank sends
// in can be foreseen. Repeated attempts run beside them, so that a silent receiver holds up no retry.
type Worker struct {
	cfg     Config
	client  *http.Client
	running atomic.Bool

	sent, acknowledged, retried metric.Int64Counter
}

// New returns a worker that is not running yet.
func New(cfg Config) (*Worker, error) {
	transport := &http.Transport{
		// No proxy: what is signed is the path that is sent, and the receiver is inside the network.
		Proxy:               nil,
		MaxIdleConnsPerHost: cfg.Retries + 1,
		IdleConnTimeout:     30 * time.Second,
	}
	w := &Worker{cfg: cfg, client: &http.Client{
		Transport: transport,
		// A redirect is not an acknowledgement, and following one would send a signature made for another path.
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}}
	meter := otel.Meter(scope)
	var err error
	if w.sent, err = meter.Int64Counter("bank_sim.notifications.sent"); err != nil {
		return nil, err
	}
	if w.acknowledged, err = meter.Int64Counter("bank_sim.notifications.acknowledged"); err != nil {
		return nil, err
	}
	if w.retried, err = meter.Int64Counter("bank_sim.notifications.retried"); err != nil {
		return nil, err
	}
	return w, nil
}

// Running says whether Run is at work.
func (w *Worker) Running() bool { return w.running.Load() }

// Run sends until ctx ends. What is not acknowledged stays in the database for the next start.
func (w *Worker) Run(ctx context.Context) {
	w.running.Store(true)
	defer w.running.Store(false)

	var loops sync.WaitGroup
	loops.Go(func() { w.repeat(ctx, w.SendFirst) })
	loops.Go(func() { w.repeat(ctx, w.SendRetries) })
	loops.Wait()
}

func (w *Worker) repeat(ctx context.Context, step func(context.Context) bool) {
	for ctx.Err() == nil {
		if step(ctx) {
			continue
		}
		select {
		case <-ctx.Done():
		case <-time.After(w.cfg.Poll):
		}
	}
}

// due lists the notifications whose time has come: those never tried, or those tried before.
func (w *Worker) due(ctx context.Context, repeated bool) []store.Notification {
	queue, err := w.cfg.Store.Queue()
	if err != nil {
		w.cfg.Logger.ErrorContext(ctx, "reading the queue", "error", err.Error())
		return nil
	}
	now := w.cfg.Now()
	var due []store.Notification
	for _, n := range queue {
		if !n.Held && (n.Attempts > 0) == repeated && !n.NextAt.After(now) {
			due = append(due, n)
		}
	}
	return due
}

// SendFirst makes the first attempt of the first notification in the queue that is due. It reports whether there was
// one and its outcome is stored.
func (w *Worker) SendFirst(ctx context.Context) bool {
	due := w.due(ctx, false)
	return len(due) > 0 && w.attempt(ctx, due[0])
}

// SendRetries repeats every notification that is due, several at once, and waits for them. It reports whether any
// outcome was stored.
func (w *Worker) SendRetries(ctx context.Context) bool {
	var (
		attempts sync.WaitGroup
		stored   atomic.Bool
	)
	slots := make(chan struct{}, w.cfg.Retries)
	for _, n := range w.due(ctx, true) {
		slots <- struct{}{}
		attempts.Go(func() {
			defer func() { <-slots }()
			if w.attempt(ctx, n) {
				stored.Store(true)
			}
		})
	}
	attempts.Wait()
	return stored.Load()
}

// attempt sends one notification once and stores the outcome. Each attempt is a trace of its own: Atlas starts a new
// one and links to it.
func (w *Worker) attempt(ctx context.Context, n store.Notification) bool {
	if ctx.Err() != nil {
		return false
	}
	number := n.Attempts + 1
	spanCtx, span := otel.Tracer(scope).Start(ctx, "notify credit", trace.WithSpanKind(trace.SpanKindClient),
		trace.WithAttributes(
			attribute.String("atlas.bank_reference", n.BankReference),
			attribute.String("bank.message_id", n.MessageID),
			attribute.Int("bank.attempt", number)))
	defer span.End()

	w.sent.Add(spanCtx, 1)
	if n.Attempts > 0 {
		w.retried.Add(spanCtx, 1)
	}

	status, err := w.post(spanCtx, n)
	if status != 0 {
		span.SetAttributes(attribute.Int("http.response.status_code", status))
	}
	if err == nil && status >= 200 && status < 300 {
		w.acknowledged.Add(spanCtx, 1)
		if err := w.cfg.Store.Acknowledged(n.Position); err != nil {
			// It will be sent again, which the receiver must bear anyway.
			w.cfg.Logger.ErrorContext(spanCtx, "storing an acknowledgement", "error", err.Error())
			return false
		}
		w.cfg.Logger.InfoContext(spanCtx, "notification acknowledged",
			"bank_reference", n.BankReference, "message_id", n.MessageID, "attempt", number)
		return true
	}
	// Stopping is not a failure of the receiver.
	if ctx.Err() != nil {
		return false
	}

	span.SetStatus(codes.Error, "not acknowledged")
	wait := Wait(number)
	if number <= loudAttempts {
		reason := []any{"status", status}
		if err != nil {
			reason = []any{"error", err.Error()}
		}
		w.cfg.Logger.InfoContext(spanCtx, "notification not acknowledged", append(reason,
			"bank_reference", n.BankReference, "message_id", n.MessageID, "attempt", number,
			"next_in", wait.String())...)
	}
	if err := w.cfg.Store.Failed(n, w.cfg.Now().Add(wait)); err != nil {
		w.cfg.Logger.ErrorContext(spanCtx, "storing a failed attempt", "error", err.Error())
		return false
	}
	return true
}

func (w *Worker) post(ctx context.Context, n store.Notification) (int, error) {
	ctx, cancel := context.WithTimeout(ctx, w.cfg.AttemptTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, w.cfg.URL, bytes.NewReader(n.Body))
	if err != nil {
		return 0, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Bank-Message-Id", n.MessageID)
	req.Header.Set("Atlas-Signature", Signature(w.cfg.Secret, w.cfg.Now().Unix(), req.Method, req.URL.RequestURI(),
		n.MessageID, n.Body))
	propagation.TraceContext{}.Inject(ctx, propagation.HeaderCarrier(req.Header))

	res, err := w.client.Do(req)
	if err != nil {
		return 0, err
	}
	// Read a little, so that the connection can be used again. The answer has no body that matters.
	_, _ = io.Copy(io.Discard, io.LimitReader(res.Body, 4<<10))
	_ = res.Body.Close()
	return res.StatusCode, nil
}
