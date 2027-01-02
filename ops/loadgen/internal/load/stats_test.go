package load

import (
	"context"
	"math"
	"testing"
	"time"
)

func TestThePercentilesOfKnownLatencies(t *testing.T) {
	s := newStats()
	for i := 1; i <= 10_000; i++ {
		s.record(posted, time.Duration(i)*time.Millisecond/10, 0, false)
	}

	got := s.latency()

	for name, pair := range map[string][2]float64{
		"p50": {got.P50, 500}, "p90": {got.P90, 900}, "p99": {got.P99, 990}, "p999": {got.P999, 999},
		"max": {got.Max, 1000},
	} {
		// Three significant figures.
		if math.Abs(pair[0]-pair[1]) > pair[1]/1000+0.1 {
			t.Errorf("%s is %v, want %v", name, pair[0], pair[1])
		}
	}
	if got.Samples != 10_000 {
		t.Error(got.Samples)
	}
}

func TestOneSlowCallShowsInTheMaximumAndNotInTheMedian(t *testing.T) {
	s := newStats()
	for range 99 {
		s.record(posted, 2*time.Millisecond, 0, false)
	}
	s.record(posted, 3*time.Second, 0, false)

	if got := s.latency(); got.P50 > 2.01 || got.P99 > 2.01 || got.P999 < 2999 || got.Max < 2999 {
		t.Errorf("%+v", got)
	}
}

// scripted answers each look with the next activity.
type scripted struct {
	looks []Activity
	stop  func()
	n     int
}

func (s *scripted) Sample(context.Context) (Activity, error) {
	a := s.looks[s.n]
	s.n++
	if s.n == len(s.looks) {
		s.stop()
	}
	return a, nil
}

func TestLockWaitsAreAddedUpFromTheSamples(t *testing.T) {
	ctx, stop := context.WithCancel(context.Background())
	defer stop()
	sampler := &scripted{stop: stop, looks: []Activity{
		{Active: 3, Waiting: map[string]int{"tuple": 1, "transactionid": 1}},
		{Active: 1},
	}}

	got := sample(ctx, sampler, time.Now(), 20*time.Millisecond)

	if got.Samples != 2 || got.WaitingMax != 2 || got.WaitingMean != 1 || got.ActiveMean != 2 ||
		got.ByEvent["tuple"] != 1 {
		t.Fatalf("%+v", got)
	}
	// Two waiting sessions in one sample of about one interval each.
	if want := 2 * got.IntervalMs / 1000; math.Abs(got.EstimatedSeconds-want) > 1e-9 || got.IntervalMs < 15 {
		t.Errorf("%+v", got)
	}
}
