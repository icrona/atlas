package checker

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"slices"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgtype"
)

// Role is the only database role the checker runs as. Any other is refused: row-level security hides rows from the
// other roles, and a check that sees no row passes.
const Role = "ledger_checker"

// Options says what to run.
type Options struct {
	// Checks names the checks to run. Empty means all.
	Checks []string
	// StateFile keeps what journal-history saw, between runs. Empty means that check is skipped.
	StateFile string
}

// run holds what the checks of one run share.
type run struct {
	options Options
	// save is set by journal-history and called after the transaction, so that only a finished run is remembered.
	save func() error
}

// Connect opens the connection of a run and refuses any role but Role.
func Connect(ctx context.Context, config *pgx.ConnConfig) (*pgx.Conn, error) {
	conn, err := pgx.ConnectConfig(ctx, config)
	if err != nil {
		return nil, fmt.Errorf("connect: %w", err)
	}
	var user string
	err = conn.QueryRow(ctx, "SELECT current_user").Scan(&user)
	if err == nil && user != Role {
		err = fmt.Errorf("connected as %q: the checker runs as %q only", user, Role)
	}
	if err != nil {
		return nil, errors.Join(err, conn.Close(ctx))
	}
	return conn, nil
}

func selected(names []string) ([]check, error) {
	for _, name := range names {
		if !slices.Contains(Names(), name) {
			return nil, fmt.Errorf("unknown check %q: the checks are %s", name, strings.Join(Names(), ", "))
		}
	}
	return slices.DeleteFunc(slices.Clone(checks), func(c check) bool {
		return len(names) > 0 && !slices.Contains(names, c.name)
	}), nil
}

// Validate says whether the named checks exist, so that a typing error is reported before a connection is made.
func Validate(names []string) error {
	_, err := selected(names)
	return err
}

// Run runs the checks in one read-only transaction at REPEATABLE READ, so that all of them see one snapshot: an entry
// posted during the run is seen whole or not at all.
func Run(ctx context.Context, conn *pgx.Conn, options Options, logger *slog.Logger) (report Report, err error) {
	toRun, err := selected(options.Checks)
	if err != nil {
		return report, err
	}
	start := time.Now()
	tx, err := conn.BeginTx(ctx, pgx.TxOptions{IsoLevel: pgx.RepeatableRead, AccessMode: pgx.ReadOnly})
	if err != nil {
		return report, fmt.Errorf("begin: %w", err)
	}
	// Nothing is written, so a rollback ends the transaction as well as a commit would.
	defer func() {
		if rollback := tx.Rollback(ctx); rollback != nil && err == nil {
			err = fmt.Errorf("rollback: %w", rollback)
		}
	}()

	report = Report{OK: true, CheckedAt: start.UTC()}
	err = tx.QueryRow(ctx, `SELECT (SELECT count(*) FROM ledger.accounts),
		(SELECT count(*) FROM ledger.journal_entries), (SELECT count(*) FROM ledger.postings)`).
		Scan(&report.Read.Accounts, &report.Read.Entries, &report.Read.Postings)
	if err != nil {
		return report, fmt.Errorf("count the rows: %w", err)
	}

	state := &run{options: options}
	for _, c := range toRun {
		began := time.Now()
		f, err := c.run(ctx, tx, state)
		if err != nil {
			return report, fmt.Errorf("check %s: %w", c.name, err)
		}
		result := Result{
			Name: c.name, Promise: c.promise, Description: c.description,
			Status: Pass, Violations: f.total, Rows: f.rows, columns: f.columns,
		}
		switch {
		case f.skipped != "":
			result.Status, result.Note = Skipped, f.skipped
		case f.total > 0:
			result.Status, report.OK = Fail, false
		}
		logger.LogAttrs(ctx, slog.LevelInfo, "check finished",
			slog.String("check", c.name), slog.String("status", string(result.Status)),
			slog.Int("violations", f.total), slog.Duration("took", time.Since(began)))
		report.Checks = append(report.Checks, result)
	}
	if state.save != nil {
		if err := state.save(); err != nil {
			return report, fmt.Errorf("write the state file: %w", err)
		}
	}
	report.DurationMS = time.Since(start).Milliseconds()
	return report, nil
}

// offenders runs a statement whose rows are all violations, and keeps the first MaxRows of them.
func offenders(ctx context.Context, tx pgx.Tx, sql string, args ...any) (found, error) {
	rows, err := tx.Query(ctx,
		fmt.Sprintf("SELECT q.*, count(*) OVER () FROM (%s) q LIMIT %d", sql, MaxRows), args...)
	if err != nil {
		return found{}, err
	}
	defer rows.Close()

	var f found
	fields := rows.FieldDescriptions()
	for _, field := range fields[:len(fields)-1] {
		f.columns = append(f.columns, field.Name)
	}
	for rows.Next() {
		values, err := rows.Values()
		if err != nil {
			return found{}, err
		}
		total, ok := values[len(values)-1].(int64)
		if !ok {
			return found{}, errors.New("the total is not a number")
		}
		f.total = int(total)
		row := Row{}
		for i, column := range f.columns {
			if values[i] != nil {
				row[column] = text(values[i])
			}
		}
		f.rows = append(f.rows, row)
	}
	return f, rows.Err()
}

func text(value any) string {
	switch v := value.(type) {
	case [16]byte:
		return pgtype.UUID{Bytes: v, Valid: true}.String()
	case pgtype.Numeric:
		// A sum of BIGINT is a NUMERIC, which prints as a struct.
		if s, err := v.MarshalJSON(); err == nil {
			return string(s)
		}
	}
	return fmt.Sprint(value)
}
