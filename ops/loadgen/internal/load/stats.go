package load

import (
	"sync"
	"time"

	"github.com/HdrHistogram/hdrhistogram-go"
)

const (
	// The histogram counts microseconds up to ten minutes, to three significant figures.
	maxLatency  = 10 * time.Minute
	maxExamples = 10
)

// Counts are operations by outcome. Posted, replayed, refused, shed and failed are how an operation ended; retried
// counts the extra attempts.
type Counts struct {
	Posted   int64 `json:"posted"`
	Replayed int64 `json:"replayed"`
	Refused  int64 `json:"refused"`
	Retried  int64 `json:"retried"`
	Shed     int64 `json:"shed"`
	Failed   int64 `json:"failed"`
}

// Latency is read from the histogram, in milliseconds.
type Latency struct {
	Samples int64   `json:"samples"`
	P50     float64 `json:"p50"`
	P90     float64 `json:"p90"`
	P99     float64 `json:"p99"`
	P999    float64 `json:"p999"`
	Max     float64 `json:"max"`
}

type outcome int

const (
	posted outcome = iota
	replayed
	refused
	shed
	failed
)

// stats gathers what the clients of one step saw. Errors count at any time. Counts and latencies count only for
// operations that began after the warm-up.
type stats struct {
	mu        sync.Mutex
	histogram *hdrhistogram.Histogram
	counts    Counts
	hot       int64
	errors    int64
	examples  []string
}

func newStats() *stats {
	return &stats{histogram: hdrhistogram.New(1, maxLatency.Microseconds(), 3)}
}

// record adds a measured operation. A latency is kept only when the ledger answered: how fast it turns a call away
// says nothing about how fast it posts.
func (s *stats) record(o outcome, took time.Duration, retried int, hot bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.counts.Retried += int64(retried)
	switch o {
	case posted:
		s.counts.Posted++
		if hot {
			s.hot++
		}
	case replayed:
		s.counts.Replayed++
	case refused:
		s.counts.Refused++
	case shed:
		s.counts.Shed++
		return
	case failed:
		s.counts.Failed++
		return
	}
	// Out of range only above maxLatency, which a deadline rules out. The value is then the maximum.
	if s.histogram.RecordValue(max(took.Microseconds(), 1)) != nil {
		_ = s.histogram.RecordValue(maxLatency.Microseconds())
	}
}

// fail counts an error: a wrong answer or an unexpected status.
func (s *stats) fail(message string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.errors++
	if len(s.examples) < maxExamples {
		s.examples = append(s.examples, message)
	}
}

func (s *stats) latency() Latency {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.histogram.TotalCount() == 0 {
		return Latency{}
	}
	ms := func(percentile float64) float64 { return float64(s.histogram.ValueAtPercentile(percentile)) / 1000 }
	return Latency{
		Samples: s.histogram.TotalCount(),
		P50:     ms(50), P90: ms(90), P99: ms(99), P999: ms(99.9),
		Max: float64(s.histogram.Max()) / 1000,
	}
}
