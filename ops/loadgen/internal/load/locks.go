package load

import (
	"context"
	"time"
)

// sampleEvery is how often the lock waits are looked at.
const sampleEvery = 100 * time.Millisecond

// Activity is one look at the sessions of the ledger's database: how many are running a statement, and how many of
// those wait for a lock, by the kind of lock.
type Activity struct {
	Active  int
	Waiting map[string]int
}

// Sampler looks at the database once.
type Sampler interface {
	Sample(ctx context.Context) (Activity, error)
}

// LockWaits is an estimate from samples of pg_stat_activity: a session seen waiting is taken to have waited for the
// whole interval. Waits shorter than the interval are caught by chance, in proportion to their length.
type LockWaits struct {
	Samples          int            `json:"samples"`
	FailedSamples    int            `json:"failed_samples"`
	IntervalMs       float64        `json:"interval_ms"`
	ActiveMean       float64        `json:"active_sessions_mean"`
	WaitingMean      float64        `json:"waiting_sessions_mean"`
	WaitingMax       int            `json:"waiting_sessions_max"`
	EstimatedSeconds float64        `json:"estimated_wait_seconds"`
	PerPostedEntryMs float64        `json:"estimated_wait_ms_per_posted_entry"`
	ByEvent          map[string]int `json:"waiting_samples_by_event"`
}

// sample looks at the database from `from` until ctx ends.
func sample(ctx context.Context, sampler Sampler, from time.Time, every time.Duration) *LockWaits {
	result := &LockWaits{ByEvent: map[string]int{}}
	select {
	case <-ctx.Done():
		return result
	case <-time.After(time.Until(from)):
	}
	var active, waiting int
	started := time.Now()
	ticker := time.NewTicker(every)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			if result.Samples > 0 {
				interval := time.Since(started).Seconds() / float64(result.Samples+result.FailedSamples)
				result.IntervalMs = interval * 1000
				result.ActiveMean = float64(active) / float64(result.Samples)
				result.WaitingMean = float64(waiting) / float64(result.Samples)
				result.EstimatedSeconds = float64(waiting) * interval
			}
			return result
		case <-ticker.C:
		}
		activity, err := sampler.Sample(ctx)
		if err != nil {
			if ctx.Err() == nil {
				result.FailedSamples++
			}
			continue
		}
		result.Samples++
		active += activity.Active
		now := 0
		for event, sessions := range activity.Waiting {
			now += sessions
			result.ByEvent[event] += sessions
		}
		waiting += now
		result.WaitingMax = max(result.WaitingMax, now)
	}
}
