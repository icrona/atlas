package load

import (
	"context"
	"errors"
	"fmt"

	"github.com/jackc/pgx/v5"
)

// activityQuery counts the sessions of the database that run a statement, by what they wait for. It needs a role that
// may see the sessions of others: a superuser or a member of pg_read_all_stats.
const activityQuery = `
SELECT coalesce(wait_event_type = 'Lock', false), coalesce(wait_event, ''), count(*)
  FROM pg_stat_activity
 WHERE datname = current_database() AND pid <> pg_backend_pid() AND state = 'active'
 GROUP BY 1, 2`

// Database samples a PostgreSQL server. It is used by one goroutine at a time.
type Database struct{ conn *pgx.Conn }

// OpenDatabase connects for reading. The password may be apart from the URL, so that it needs no escaping.
func OpenDatabase(ctx context.Context, url, password string) (*Database, error) {
	config, err := pgx.ParseConfig(url)
	if err != nil {
		// The parser's message can repeat the value, which can hold a password.
		return nil, errors.New("the database address is not a PostgreSQL connection URL")
	}
	if password != "" {
		config.Password = password
	}
	config.RuntimeParams["application_name"] = "loadgen"
	config.RuntimeParams["default_transaction_read_only"] = "on"
	conn, err := pgx.ConnectConfig(ctx, config)
	if err != nil {
		return nil, fmt.Errorf("connect to the database: %w", err)
	}
	var seesAll bool
	err = conn.QueryRow(ctx, `SELECT pg_has_role('pg_read_all_stats', 'USAGE')`).Scan(&seesAll)
	if err == nil && !seesAll {
		// Without it the waits of the ledger's sessions are hidden, and the result would read as "no waits".
		err = errors.New("the role may not see the sessions of others: it needs pg_read_all_stats")
	}
	if err != nil {
		return nil, errors.Join(err, conn.Close(ctx))
	}
	return &Database{conn}, nil
}

// Close closes the connection.
func (d *Database) Close(ctx context.Context) error { return d.conn.Close(ctx) }

// Sample implements Sampler.
func (d *Database) Sample(ctx context.Context) (Activity, error) {
	rows, err := d.conn.Query(ctx, activityQuery)
	if err != nil {
		return Activity{}, err
	}
	activity := Activity{Waiting: map[string]int{}}
	var isLock bool
	var event string
	var sessions int
	_, err = pgx.ForEachRow(rows, []any{&isLock, &event, &sessions}, func() error {
		activity.Active += sessions
		if isLock {
			activity.Waiting[event] += sessions
		}
		return nil
	})
	return activity, err
}
