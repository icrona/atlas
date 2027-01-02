package checker

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"maps"
	"os"
	"path/filepath"
	"slices"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgtype"
)

// A month is closed this long after its end. An entry takes its id before it commits, so one with an id of the old
// month can still be committing just after midnight.
const closingDelay = time.Hour

// partitionState is what a closed partition held when it was last seen.
type partitionState struct {
	Rows int64  `json:"rows"`
	Hash string `json:"hash"`
}

// history is the state file. Through is the start of the first month that was still open: every partition before it
// was read, so one that is not listed was empty.
type history struct {
	Through    time.Time                 `json:"through"`
	Partitions map[string]partitionState `json:"partitions"`
}

// The columns are listed, not "*", so that a column added by a later migration does not read as a change. Each row is
// hashed, and the hashes are hashed in id order.
const closedPartitions = `
SELECT c.relname, count(*),
       encode(sha256(string_agg(sha256(convert_to(ROW(e.id, e.idempotency_key, e.request_hash, e.marketplace_id,
           e.kind, e.reference, e.bank_reference, e.reverses_entry_id, e.actor, e.reason, e.trace_id,
           e.effective_at, e.created_at)::text, 'UTF8')), ''::bytea ORDER BY e.id)), 'hex')
FROM ledger.journal_entries e
JOIN pg_class c ON c.oid = e.tableoid
WHERE e.id < $1
GROUP BY c.relname
UNION ALL
SELECT c.relname, count(*),
       encode(sha256(string_agg(sha256(convert_to(ROW(p.entry_id, p.id, p.marketplace_id, p.account_id, p.side,
           p.amount_minor, p.currency)::text, 'UTF8')), ''::bytea ORDER BY p.entry_id, p.id)), 'hex')
FROM ledger.postings p
JOIN pg_class c ON c.oid = p.tableoid
WHERE p.entry_id < $1
GROUP BY c.relname`

// journalHistory is I2: the rows of closed months are the ones that the last run saw.
func journalHistory(ctx context.Context, tx pgx.Tx, r *run) (found, error) {
	path := r.options.StateFile
	if path == "" {
		return found{skipped: "no state file is set, so there is no earlier run to compare with"}, nil
	}
	last, err := readHistory(path)
	if err != nil {
		return found{}, err
	}

	// So that the text of a time does not depend on who runs the checker.
	if _, err := tx.Exec(ctx, "SET LOCAL timezone = 'UTC'; SET LOCAL datestyle = 'ISO, YMD'"); err != nil {
		return found{}, err
	}
	var now time.Time
	if err := tx.QueryRow(ctx, "SELECT now()").Scan(&now); err != nil {
		return found{}, err
	}
	closed := now.Add(-closingDelay).UTC()
	through := time.Date(closed.Year(), closed.Month(), 1, 0, 0, 0, 0, time.UTC)

	rows, err := tx.Query(ctx, closedPartitions, firstUUIDOf(through))
	if err != nil {
		return found{}, err
	}
	seen := history{Through: through, Partitions: map[string]partitionState{}}
	var name string
	var state partitionState
	if _, err := pgx.ForEachRow(rows, []any{&name, &state.Rows, &state.Hash}, func() error {
		seen.Partitions[name] = state
		return nil
	}); err != nil {
		return found{}, err
	}

	f := found{columns: []string{"partition", "rows_before", "rows_now", "problem"}}
	f.rows = changes(last, seen)
	f.total = len(f.rows)
	f.rows = f.rows[:min(len(f.rows), MaxRows)]
	// A failed run keeps the old file, so that it fails again until someone has looked.
	if f.total == 0 {
		r.save = func() error { return writeHistory(path, seen) }
		// A pass would say that something was compared.
		if len(last.Partitions) == 0 {
			f.skipped = fmt.Sprintf("no earlier run saw a closed month with rows, so nothing was compared; "+
				"closed partitions recorded for the next run: %d", len(seen.Partitions))
		}
	}
	return f, nil
}

func changes(last, now history) []Row {
	names := maps.Clone(last.Partitions)
	if names == nil {
		names = map[string]partitionState{}
	}
	maps.Copy(names, now.Partitions)

	var rows []Row
	for _, name := range slices.Sorted(maps.Keys(names)) {
		before, known := last.Partitions[name]
		after := now.Partitions[name]
		problem := ""
		switch {
		case known && before != after && before.Rows == after.Rows:
			problem = "a row was changed"
		case known && before != after:
			problem = "rows were added or removed"
		case !known && monthOf(name).Before(last.Through):
			problem = "rows appeared in a month that was empty"
		}
		if problem != "" {
			rows = append(rows, Row{
				"partition": name, "problem": problem,
				"rows_before": fmt.Sprint(before.Rows), "rows_now": fmt.Sprint(after.Rows),
			})
		}
	}
	return rows
}

// monthOf reads the month of a partition from its name, for example postings_y2026m12. A name without one gives the
// zero time, which is before any month.
func monthOf(partition string) time.Time {
	month, err := time.Parse("_y2006m01", partition[max(0, len(partition)-len("_y2006m01")):])
	if err != nil {
		return time.Time{}
	}
	return month
}

// firstUUIDOf is the smallest UUID version 7 of an instant, which is how the partitions are bounded.
func firstUUIDOf(instant time.Time) pgtype.UUID {
	id := pgtype.UUID{Valid: true}
	var millis [8]byte
	binary.BigEndian.PutUint64(millis[:], uint64(max(0, instant.UnixMilli()))) // #nosec G115 -- not negative
	// The time is the first 48 bits.
	copy(id.Bytes[:6], millis[2:])
	return id
}

func readHistory(path string) (history, error) {
	var h history
	content, err := os.ReadFile(filepath.Clean(path))
	if errors.Is(err, fs.ErrNotExist) {
		return h, nil
	}
	if err != nil {
		return h, fmt.Errorf("read the state file: %w", err)
	}
	if err := json.Unmarshal(content, &h); err != nil {
		return h, fmt.Errorf("the state file is not readable: %w", err)
	}
	return h, nil
}

// writeHistory replaces the file in one step, so that an interrupted run leaves the old one.
func writeHistory(path string, h history) error {
	content, err := json.MarshalIndent(h, "", "  ")
	if err != nil {
		return err
	}
	next := filepath.Clean(path) + ".next"
	if err := os.WriteFile(next, content, 0o600); err != nil {
		return err
	}
	return os.Rename(next, filepath.Clean(path))
}
