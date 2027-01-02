package main

import (
	"context"
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/testcontainers/testcontainers-go"
	"github.com/testcontainers/testcontainers-go/wait"

	"github.com/icrona/atlas/services/edge-api/internal/adapter/postgres"
)

const (
	superuserPassword = "dev-only-postgres" // #nosec G101
	migratorPassword  = "dev-only-migrator" // #nosec G101
	appPassword       = "dev-only-edge"     // #nosec G101
	checkerPassword   = "dev-only-checker"  // #nosec G101
)

var (
	startOnce sync.Once
	server    string // host:port
	container testcontainers.Container
	startErr  error
	databases atomic.Int64
)

func TestMain(m *testing.M) {
	code := m.Run()
	if container != nil {
		if err := testcontainers.TerminateContainer(container); err != nil {
			fmt.Fprintln(os.Stderr, err)
			code = 1
		}
	}
	os.Exit(code)
}

func dsn(user, password, database string) string {
	return fmt.Sprintf("postgres://%s:%s@%s/%s?sslmode=disable", user, password, server, database)
}

// startPostgres runs the pinned PostgreSQL with edge-api's own role script, as Compose does.
func startPostgres(ctx context.Context) error {
	pins, err := os.ReadFile("../../../../versions.env")
	if err != nil {
		return err
	}
	image := regexp.MustCompile(`(?m)^POSTGRES_IMAGE=(.+)$`).FindSubmatch(pins)
	if image == nil {
		return errors.New("versions.env has no POSTGRES_IMAGE")
	}
	roles, err := filepath.Abs("../../db/init-roles.sh")
	if err != nil {
		return err
	}
	container, err = testcontainers.Run(ctx, string(image[1]),
		testcontainers.WithEnv(map[string]string{ // #nosec G101 -- test values
			"POSTGRES_PASSWORD":         superuserPassword,
			"EDGE_DB_MIGRATOR_PASSWORD": migratorPassword,
			"EDGE_DB_PASSWORD":          appPassword,
			"EDGE_DB_CHECKER_PASSWORD":  checkerPassword,
		}),
		testcontainers.WithFiles(testcontainers.ContainerFile{
			HostFilePath: roles, ContainerFilePath: "/docker-entrypoint-initdb.d/11-edge-roles.sh", FileMode: 0o755,
		}),
		testcontainers.WithExposedPorts("5432/tcp"),
		// The first "ready" is the server that runs the init scripts, which does not listen on TCP.
		testcontainers.WithWaitStrategy(wait.ForLog("database system is ready to accept connections").
			WithOccurrence(2).WithStartupTimeout(3*time.Minute)),
	)
	if err != nil {
		return err
	}
	host, err := container.Host(ctx)
	if err != nil {
		return err
	}
	port, err := container.MappedPort(ctx, "5432/tcp")
	if err != nil {
		return err
	}
	server = net.JoinHostPort(host, strconv.Itoa(int(port.Num())))
	return nil
}

// database is one fresh copy of the edge database.
type database struct {
	name string
	// admin is a superuser, which sets up and breaks what the service's role cannot.
	admin *pgx.Conn
}

// newDatabase makes a database as the role script leaves it, and migrates it unless asked not to.
func newDatabase(t *testing.T, migrated bool) database {
	t.Helper()
	ctx := context.Background()
	startOnce.Do(func() { startErr = startPostgres(ctx) })
	if startErr != nil {
		t.Fatalf("start PostgreSQL: %v", startErr)
	}
	name := fmt.Sprintf("edge_%d", databases.Add(1))
	super := connect(t, dsn("postgres", superuserPassword, "postgres"))
	for _, statement := range []string{
		"CREATE DATABASE " + name + " OWNER edge_migrator",
		"REVOKE ALL ON DATABASE " + name + " FROM PUBLIC",
		"GRANT CONNECT ON DATABASE " + name + " TO edge_app, edge_checker",
	} {
		exec(t, super, statement)
	}
	if migrated {
		if err := postgres.Migrate(ctx, dsn("", "", name), "edge_migrator", migratorPassword); err != nil {
			t.Fatal(err)
		}
	}
	return database{name: name, admin: connect(t, dsn("postgres", superuserPassword, name))}
}

func connect(t *testing.T, url string) *pgx.Conn {
	t.Helper()
	conn, err := pgx.Connect(context.Background(), url)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.Close(context.Background()) })
	return conn
}

func exec(t *testing.T, conn *pgx.Conn, statement string, args ...any) {
	t.Helper()
	if _, err := conn.Exec(context.Background(), statement, args...); err != nil {
		t.Fatalf("%s: %v", statement, err)
	}
}

func query[T any](t *testing.T, conn *pgx.Conn, statement string, args ...any) T {
	t.Helper()
	var value T
	if err := conn.QueryRow(context.Background(), statement, args...).Scan(&value); err != nil {
		t.Fatalf("%s: %v", statement, err)
	}
	return value
}

// marketplace stores one, as registration will.
func (d database) marketplace(t *testing.T, id, state string) {
	t.Helper()
	exec(t, d.admin, `INSERT INTO marketplaces (id, name, state, scope, idempotency_key, request_hash,
		requested_fee_rule) VALUES ($1, 'Example market', $2, 'platform:test', $3, '\x01', '{}')`, id, state, id)
}

func execError(conn *pgx.Conn) func(string) error {
	return func(statement string) error {
		_, err := conn.Exec(context.Background(), statement)
		return err
	}
}
