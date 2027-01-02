package grpcadapter

import (
	"context"
	"math/rand/v2"
	"slices"
	"sync"
	"time"
)

// The retry of calls between services (architecture, section 7.3).
const (
	// budgetWindow and budgetShare: at most a tenth of the calls in any 10 seconds may be retries.
	budgetWindow = 10 * time.Second
	budgetShare  = 10
	// maxJitter bounds the random wait before the retry, so that callers that failed together do not return together.
	maxJitter = 100 * time.Millisecond
)

// budget counts the calls of one client in the last 10 seconds.
type budget struct {
	now func() time.Time

	mu      sync.Mutex
	calls   []time.Time // every attempt, retries included
	retries []time.Time
}

// called records a first attempt.
func (b *budget) called() {
	b.mu.Lock()
	defer b.mu.Unlock()
	now := b.now()
	b.forget(now)
	b.calls = append(b.calls, now)
}

// retry records a retry and says true, unless it would make more than a tenth of the calls retries.
func (b *budget) retry() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	now := b.now()
	b.forget(now)
	if (len(b.retries)+1)*budgetShare > len(b.calls)+1 {
		return false
	}
	b.calls = append(b.calls, now)
	b.retries = append(b.retries, now)
	return true
}

// forget drops what is older than the window. Both lists are in time order.
func (b *budget) forget(now time.Time) {
	old := func(at time.Time) bool { return now.Sub(at) >= budgetWindow }
	for _, list := range []*[]time.Time{&b.calls, &b.retries} {
		first := slices.IndexFunc(*list, func(at time.Time) bool { return !old(at) })
		if first < 0 {
			first = len(*list)
		}
		*list = (*list)[first:]
	}
}

// pause waits a random time before a retry. It says false when the caller's deadline leaves no room for it.
func pause(ctx context.Context) bool {
	wait := rand.N(maxJitter) //nolint:gosec // Spreads retries out; nothing secret depends on it.
	if deadline, ok := ctx.Deadline(); ok && time.Until(deadline) <= wait {
		return false
	}
	timer := time.NewTimer(wait)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return true
	}
}
