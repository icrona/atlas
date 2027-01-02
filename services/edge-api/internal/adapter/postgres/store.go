// Package postgres is edge-api's own database: the adapter behind the store ports of the use cases.
package postgres

import (
	"context"
	"errors"
	"fmt"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/icrona/atlas/services/edge-api/internal/app"
	"github.com/icrona/atlas/services/edge-api/internal/domain"
	"github.com/icrona/atlas/services/edge-api/internal/gen/db"
)

const (
	// slotWait caps the wait for a connection that another request holds (calls between services). Past it the call is
	// turned away. Opening a new connection is not waiting, and has its own limit.
	slotWait = 250 * time.Millisecond
	// connectTimeout bounds a connection to a server that does not answer.
	connectTimeout = 2 * time.Second
)

// Store reads and writes the edge database with the service's role.
type Store struct {
	pool *pgxpool.Pool
	// probe is the one connection of readiness, so that a busy instance is still seen as ready and the pool is never
	// asked for more than its slots.
	probe *pgxpool.Pool
	// slots has one place for each connection of the pool. The pool's own wait also covers opening a connection.
	slots chan struct{}
}

// Open returns a store. It does not connect yet, so that edge-api starts while the database is away.
func Open(ctx context.Context, databaseURL, user, password string, poolSize int) (*Store, error) {
	config, err := pgxpool.ParseConfig(databaseURL)
	if err != nil {
		// The message of the parser can repeat the URL, and with it a password written into it.
		return nil, errors.New("the database URL is not a PostgreSQL URL")
	}
	config.ConnConfig.User = user
	config.ConnConfig.Password = password
	config.ConnConfig.ConnectTimeout = connectTimeout
	config.ConnConfig.RuntimeParams["application_name"] = "edge-api"
	config.MaxConns = int32(poolSize) //nolint:gosec // The configuration bounds it.
	probeConfig := config.Copy()
	probeConfig.MaxConns = 1
	pool, err := pgxpool.NewWithConfig(ctx, config)
	if err != nil {
		return nil, fmt.Errorf("database pool: %w", err)
	}
	probe, err := pgxpool.NewWithConfig(ctx, probeConfig)
	if err != nil {
		pool.Close()
		return nil, fmt.Errorf("database pool of readiness: %w", err)
	}
	return &Store{pool: pool, probe: probe, slots: make(chan struct{}, poolSize)}, nil
}

// Close ends the connections.
func (s *Store) Close() {
	s.pool.Close()
	s.probe.Close()
}

// Ready says whether the database is reachable and its schema is at least the one this image needs.
func (s *Store) Ready(ctx context.Context) error {
	var version int64
	err := s.probe.QueryRow(ctx, "SELECT coalesce(max(version_id), 0) FROM goose_db_version WHERE is_applied").
		Scan(&version)
	if err != nil {
		return fmt.Errorf("database: %w", err)
	}
	needed, err := latestVersion()
	if err != nil {
		return err
	}
	if version < needed {
		return fmt.Errorf("database schema is at version %d, below %d", version, needed)
	}
	return nil
}

// FindKey returns the key and the state of its marketplace.
func (s *Store) FindKey(ctx context.Context, keyID string) (app.KeyRecord, error) {
	var record app.KeyRecord
	err := s.withConnection(ctx, func(conn *pgxpool.Conn) error {
		row, err := db.New(conn).FindKey(ctx, keyID)
		if err != nil {
			return err
		}
		record = app.KeyRecord{
			KeyID: row.KeyID, MarketplaceID: row.MarketplaceID.String(), State: domain.KeyState(row.State),
			MarketplaceState: domain.MarketplaceState(row.MarketplaceState), SealedSecret: row.SecretEncrypted,
		}
		if row.LastUsedAt != nil {
			record.LastUsedAt = *row.LastUsedAt
		}
		return nil
	})
	return record, err
}

// TouchKey writes that a key was used now, by the database's clock. It is not worth a wait: with every connection
// taken it writes nothing, and a later request does.
func (s *Store) TouchKey(ctx context.Context, marketplaceID, keyID string) error {
	id, err := uuid.Parse(marketplaceID)
	if err != nil {
		return fmt.Errorf("marketplace id: %w", err)
	}
	select {
	case s.slots <- struct{}{}:
		defer func() { <-s.slots }()
	default:
		return nil
	}
	return translate(db.New(s.pool).TouchKey(ctx, db.TouchKeyParams{MarketplaceID: id, KeyID: keyID}))
}

// InKeyTransaction runs work in one transaction, and commits it when work returns nil.
func (s *Store) InKeyTransaction(ctx context.Context, work func(app.KeyTransaction) error) error {
	return s.withConnection(ctx, func(conn *pgxpool.Conn) error {
		return pgx.BeginFunc(ctx, conn, func(tx pgx.Tx) error {
			return work(keyTransaction{db.New(tx)})
		})
	})
}

type keyTransaction struct{ q *db.Queries }

func (t keyTransaction) LockMarketplace(ctx context.Context, marketplaceID string) (domain.MarketplaceState, error) {
	id, err := uuid.Parse(marketplaceID)
	if err != nil {
		return "", app.ErrNotFound
	}
	state, err := t.q.LockMarketplace(ctx, id)
	return domain.MarketplaceState(state), translate(err)
}

func (t keyTransaction) KeyByIdempotencyKey(ctx context.Context, marketplaceID, idempotencyKey string,
) (app.APIKey, []byte, error) {
	id, err := uuid.Parse(marketplaceID)
	if err != nil {
		return app.APIKey{}, nil, app.ErrNotFound
	}
	row, err := t.q.KeyByIdempotencyKey(ctx, db.KeyByIdempotencyKeyParams{MarketplaceID: id,
		IdempotencyKey: idempotencyKey})
	if err != nil {
		return app.APIKey{}, nil, translate(err)
	}
	return app.APIKey{
		ID: row.KeyID, MarketplaceID: marketplaceID, Name: row.Name, State: domain.KeyState(row.State),
		CreatedBy: row.CreatedBy, CreatedAt: row.CreatedAt,
	}, row.RequestHash, nil
}

func (t keyTransaction) CountActiveKeys(ctx context.Context, marketplaceID string) (int, error) {
	id, err := uuid.Parse(marketplaceID)
	if err != nil {
		return 0, app.ErrNotFound
	}
	n, err := t.q.CountActiveKeys(ctx, id)
	return int(n), translate(err)
}

func (t keyTransaction) InsertKey(ctx context.Context, key app.NewAPIKey) (app.APIKey, error) {
	id, err := uuid.Parse(key.MarketplaceID)
	if err != nil {
		return app.APIKey{}, app.ErrNotFound
	}
	created, err := t.q.InsertKey(ctx, db.InsertKeyParams{
		KeyID: key.ID, MarketplaceID: id, IdempotencyKey: key.IdempotencyKey, RequestHash: key.RequestHash,
		Name: key.Name, SecretEncrypted: key.SealedSecret, State: string(key.State), CreatedBy: key.CreatedBy,
	})
	stored := key.APIKey
	stored.CreatedAt = created
	return stored, translate(err)
}

func (t keyTransaction) ConfirmKey(ctx context.Context, marketplaceID, keyID string) error {
	id, err := uuid.Parse(marketplaceID)
	if err != nil {
		return app.ErrNotFound
	}
	return translate(t.q.ConfirmKey(ctx, db.ConfirmKeyParams{MarketplaceID: id, KeyID: keyID}))
}

// withConnection runs work on a connection, and says in the words of the use cases what went wrong.
func (s *Store) withConnection(ctx context.Context, work func(*pgxpool.Conn) error) error {
	wait := time.NewTimer(slotWait)
	defer wait.Stop()
	select {
	case s.slots <- struct{}{}:
		defer func() { <-s.slots }()
	case <-wait.C:
		return fmt.Errorf("%w: every database connection is taken", app.ErrOverloaded)
	case <-ctx.Done():
		return fmt.Errorf("%w: database: %w", app.ErrUnavailable, ctx.Err())
	}
	// With a place taken there is a connection, or room to open one.
	conn, err := s.pool.Acquire(ctx)
	if err != nil {
		return fmt.Errorf("%w: database: %w", app.ErrUnavailable, err)
	}
	defer conn.Release()
	return translate(work(conn))
}

// translate maps what the database says. A server that cannot be reached, or that is shutting down, is "unavailable";
// an error in a statement is a defect and stays as it is.
func translate(err error) error {
	var server *pgconn.PgError
	var connect *pgconn.ConnectError
	switch {
	case err == nil:
		return nil
	case errors.Is(err, pgx.ErrNoRows):
		return app.ErrNotFound
	case errors.As(err, &connect), pgconn.SafeToRetry(err), pgconn.Timeout(err):
		return fmt.Errorf("%w: database: %w", app.ErrUnavailable, err)
	case errors.As(err, &server):
		// Class 08 is a connection problem and 57 an operator's stop. 55P03 is a row that another transaction held
		// past lock_timeout: a later try may get it.
		if len(server.Code) >= 2 && (server.Code[:2] == "08" || server.Code[:2] == "57" || server.Code == "55P03") {
			return fmt.Errorf("%w: database: %w", app.ErrUnavailable, err)
		}
		return err
	default:
		return err
	}
}
