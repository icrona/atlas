package load

import (
	"fmt"
	"io"
	"maps"
	"runtime"
	"slices"
	"strings"
	"text/tabwriter"
	"time"
)

// closedLoop is said with every result: it changes what the percentiles mean.
const closedLoop = "Closed loop: a client sends its next call only after the answer to the one before. While the " +
	"ledger is slow, fewer calls are sent, so slow periods are under-represented in the percentiles (coordinated " +
	"omission). They describe the latency at this number of clients, not at a fixed arrival rate."

// Step is the result for one number of clients. Latencies are of answered calls, from the first attempt to the
// answer. Counts and latencies are of operations that began after the warm-up.
type Step struct {
	Clients          int        `json:"clients"`
	StartedAt        time.Time  `json:"started_at"`
	EndedAt          time.Time  `json:"ended_at"`
	Interrupted      bool       `json:"interrupted"`
	MeasuredSeconds  float64    `json:"measured_seconds"`
	EntriesPerSecond float64    `json:"entries_per_second"`
	Counts           Counts     `json:"counts"`
	HotShare         float64    `json:"hot_share_of_posted"`
	LatencyMs        Latency    `json:"latency_ms"`
	LockWaits        *LockWaits `json:"lock_waits"`
	Errors           int64      `json:"errors"`
	Examples         []string   `json:"error_examples,omitempty"`
}

// Report is the whole run. The names in its JSON are stable, so that runs can be compared.
type Report struct {
	Tool          string    `json:"tool"`
	GoVersion     string    `json:"go_version"`
	Platform      string    `json:"platform"`
	CPUs          int       `json:"cpus"`
	LedgerAddress string    `json:"ledger_address"`
	StartedAt     time.Time `json:"started_at"`
	EndedAt       time.Time `json:"ended_at"`
	Settings      Settings  `json:"settings"`
	Method        string    `json:"method"`
	BalanceCheck  string    `json:"balance_check"`
	Steps         []Step    `json:"steps"`
	Errors        int64     `json:"errors"`
	Interrupted   bool      `json:"interrupted"`
	OK            bool      `json:"ok"`
}

func newReport(settings Settings) Report {
	settings.DurationSeconds = settings.Duration.Seconds()
	settings.WarmupSeconds = settings.Warmup.Seconds()
	settings.DeadlineSeconds = settings.Deadline.Seconds()
	return Report{
		Tool:      "loadgen",
		GoVersion: runtime.Version(),
		Platform:  runtime.GOOS + "/" + runtime.GOARCH,
		CPUs:      runtime.NumCPU(),
		StartedAt: time.Now().UTC(),
		Settings:  settings,
		Method:    closedLoop,
		BalanceCheck: "Not checked here: payments may not read balances. Every answer is checked against its request " +
			"and every replay against its first answer. Run invariant-checker after the run.",
		Steps: []Step{},
	}
}

func (r *Report) add(step Step) {
	r.Steps = append(r.Steps, step)
	r.Errors += step.Errors
}

func (r *Report) finish(interrupted bool) {
	r.EndedAt = time.Now().UTC()
	r.Interrupted = interrupted
	r.OK = r.Errors == 0
}

// WriteText writes the report for a person.
func (r Report) WriteText(w io.Writer) error {
	var b strings.Builder
	fmt.Fprintf(&b, "ledger %s, %s on %s\n\n", r.LedgerAddress, r.GoVersion, r.Platform)
	t := tabwriter.NewWriter(&b, 0, 0, 2, ' ', tabwriter.AlignRight)
	// The writes are kept in memory, and Flush reports what failed.
	_, _ = fmt.Fprintln(t, "clients\tentries/s\tp50 ms\tp90 ms\tp99 ms\tp99.9 ms\tmax ms\t"+
		"posted\treplayed\trefused\tretried\tshed\tfailed\tlock wait ms/entry\t")
	for _, s := range r.Steps {
		wait := "-"
		if s.LockWaits != nil && s.LockWaits.Samples > 0 {
			wait = fmt.Sprintf("%.1f", s.LockWaits.PerPostedEntryMs)
		}
		l, c := s.LatencyMs, s.Counts
		_, _ = fmt.Fprintf(t, "%d\t%.1f\t%.1f\t%.1f\t%.1f\t%.1f\t%.1f\t%d\t%d\t%d\t%d\t%d\t%d\t%s\t\n",
			s.Clients, s.EntriesPerSecond, l.P50, l.P90, l.P99, l.P999, l.Max,
			c.Posted, c.Replayed, c.Refused, c.Retried, c.Shed, c.Failed, wait)
	}
	if err := t.Flush(); err != nil {
		return err
	}
	for _, s := range r.Steps {
		if s.LockWaits != nil && len(s.LockWaits.ByEvent) > 0 {
			events := make([]string, 0, len(s.LockWaits.ByEvent))
			for _, name := range slices.Sorted(maps.Keys(s.LockWaits.ByEvent)) {
				events = append(events, fmt.Sprintf("%s=%d", name, s.LockWaits.ByEvent[name]))
			}
			fmt.Fprintf(&b, "lock waits at %d clients, sessions seen by kind: %s\n", s.Clients, strings.Join(events, " "))
		}
		for _, example := range s.Examples {
			fmt.Fprintf(&b, "error at %d clients: %s\n", s.Clients, example)
		}
	}
	fmt.Fprintf(&b, "\n%s\n%s\n", r.Method, r.BalanceCheck)
	if r.Interrupted {
		fmt.Fprintln(&b, "Interrupted: the result is partial.")
	}
	fmt.Fprintf(&b, "errors: %d\n", r.Errors)
	_, err := io.WriteString(w, b.String())
	return err
}
