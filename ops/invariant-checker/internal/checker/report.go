// Package checker recomputes the ledger's promises from its rows. It shares no code with the ledger, so that a bug
// there cannot hide the same bug here (ADR-0017).
package checker

import (
	"fmt"
	"io"
	"strings"
	"time"
)

// Status is the outcome of one check.
type Status string

// The outcomes. A skipped check proves nothing and does not fail a run.
const (
	Pass    Status = "pass"
	Fail    Status = "fail"
	Skipped Status = "skipped"
)

// MaxRows bounds the offending rows that a result names. Violations counts them all.
const MaxRows = 20

// Row is one offending row: column name to value. A null column is left out.
type Row map[string]string

// Result is what one check found.
type Result struct {
	Name        string `json:"name"`
	Promise     string `json:"promise"`
	Description string `json:"description"`
	Status      Status `json:"status"`
	Violations  int    `json:"violations"`
	Rows        []Row  `json:"rows,omitempty"`
	Note        string `json:"note,omitempty"`

	columns []string
}

// Counts says how much was read. A run that saw nothing also passes, so the reader should see it.
type Counts struct {
	Accounts int64 `json:"accounts"`
	Entries  int64 `json:"entries"`
	Postings int64 `json:"postings"`
}

// Report is the outcome of a run.
type Report struct {
	OK         bool      `json:"ok"`
	CheckedAt  time.Time `json:"checkedAt"`
	DurationMS int64     `json:"durationMs"`
	Read       Counts    `json:"read"`
	Checks     []Result  `json:"checks"`
}

// WriteText writes the report for a person to read.
func (r Report) WriteText(w io.Writer) error {
	var b strings.Builder
	for _, c := range r.Checks {
		fmt.Fprintf(&b, "%-7s  %-19s  %-9s  %s\n", strings.ToUpper(string(c.Status)), c.Name, c.Promise, c.Description)
		if c.Note != "" {
			fmt.Fprintf(&b, "         note: %s\n", c.Note)
		}
		for _, row := range c.Rows {
			b.WriteString("        ")
			for _, column := range c.columns {
				if value, ok := row[column]; ok {
					fmt.Fprintf(&b, " %s=%q", column, value)
				}
			}
			b.WriteString("\n")
		}
		if c.Violations > len(c.Rows) {
			fmt.Fprintf(&b, "         and %d more\n", c.Violations-len(c.Rows))
		}
	}
	count := map[Status]int{}
	for _, c := range r.Checks {
		count[c.Status]++
	}
	// A skipped check proves nothing, so it is not counted with those that passed.
	verdict := "No check failed"
	if !r.OK {
		verdict = "AT LEAST ONE CHECK FAILED"
	}
	fmt.Fprintf(&b, "%s: %d passed, %d failed, %d skipped. Read %d accounts, %d entries, %d postings in %d ms.\n",
		verdict, count[Pass], count[Fail], count[Skipped],
		r.Read.Accounts, r.Read.Entries, r.Read.Postings, r.DurationMS)
	_, err := io.WriteString(w, b.String())
	return err
}
