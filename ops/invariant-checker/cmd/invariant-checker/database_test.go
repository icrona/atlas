package main

import (
	"context"
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strconv"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/testcontainers/testcontainers-go"
	"github.com/testcontainers/testcontainers-go/wait"
)

// A PostgreSQL set up as in the real environments: the ledger's own role script, then its own migrations. Each test
// works on a copy of one seeded database. Passwords are test values.

const (
	root              = "../../../../"
	superuserPassword = "dev-only-postgres" // #nosec G101
	migratorPassword  = "dev-only-migrator" // #nosec G101
	platformPassword  = "dev-only-platform" // #nosec G101
	checkerPassword   = "dev-only-checker"  // #nosec G101
)

var errNoMigrations = errors.New("the migrations were not read")

var (
	startOnce sync.Once
	server    string // host:port
	container testcontainers.Container
	startErr  error
	copies    atomic.Int64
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

func url(user, password, database string) string {
	return fmt.Sprintf("postgres://%s:%s@%s/%s?sslmode=disable", user, password, server, database)
}

func postgresImage() (string, error) {
	pins, err := os.ReadFile(root + "versions.env")
	if err != nil {
		return "", err
	}
	match := regexp.MustCompile(`(?m)^POSTGRES_IMAGE=(.+)$`).FindSubmatch(pins)
	if match == nil {
		return "", fmt.Errorf("versions.env has no POSTGRES_IMAGE")
	}
	return string(match[1]), nil
}

func start(ctx context.Context) error {
	image, err := postgresImage()
	if err != nil {
		return err
	}
	roles, err := filepath.Abs(root + "services/ledger/db/init-roles.sh")
	if err != nil {
		return err
	}
	container, err = testcontainers.Run(ctx, image,
		testcontainers.WithEnv(map[string]string{ // #nosec G101 -- test values
			"POSTGRES_PASSWORD":           superuserPassword,
			"LEDGER_DB_MIGRATOR_PASSWORD": migratorPassword,
			"LEDGER_DB_PASSWORD":          platformPassword,
			"LEDGER_DB_TENANT_PASSWORD":   "dev-only-tenant",
			"LEDGER_DB_CHECKER_PASSWORD":  checkerPassword,
		}),
		testcontainers.WithFiles(testcontainers.ContainerFile{
			HostFilePath: roles, ContainerFilePath: "/docker-entrypoint-initdb.d/10-ledger-roles.sh", FileMode: 0o755,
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

	if err := migrate(ctx); err != nil {
		return fmt.Errorf("migrate: %w", err)
	}
	return seed(ctx)
}

// migrate applies the ledger's SQL files in version order with the migrator role, as Flyway does. Before the first
// one, Flyway makes the schema and its history table, which V1 grants a right on.
func migrate(ctx context.Context) error {
	files, err := filepath.Glob(root + "services/ledger/src/main/resources/db/migration/V*__*.sql")
	if err != nil || len(files) == 0 {
		return fmt.Errorf("%d migrations found: %w", len(files), errors.Join(err, errNoMigrations))
	}
	version := func(path string) int {
		var v int
		if _, err := fmt.Sscanf(filepath.Base(path), "V%d__", &v); err != nil {
			panic(path + " has no version number")
		}
		return v
	}
	slices.SortFunc(files, func(a, b string) int { return version(a) - version(b) })

	conn, err := pgx.Connect(ctx, url("ledger_migrator", migratorPassword, "ledger"))
	if err != nil {
		return err
	}
	defer func() { _ = conn.Close(ctx) }()
	scripts := []string{"CREATE SCHEMA ledger; CREATE TABLE ledger.flyway_schema_history (installed_rank INT)"}
	for _, file := range files {
		script, err := os.ReadFile(filepath.Clean(file))
		if err != nil {
			return err
		}
		scripts = append(scripts, string(script))
	}
	for i, script := range scripts {
		// Several statements in one message run in one transaction, as one migration does.
		if _, err := conn.PgConn().Exec(ctx, script).ReadAll(); err != nil {
			return fmt.Errorf("script %d: %w", i, err)
		}
	}
	return nil
}

// database is one copy of the seeded database.
type database struct {
	name string
	// admin is a superuser, which can break what no runtime role can.
	admin *pgx.Conn
}

func newDatabase(t *testing.T) database {
	t.Helper()
	ctx := context.Background()
	startOnce.Do(func() { startErr = start(ctx) })
	if startErr != nil {
		t.Fatalf("start PostgreSQL: %v", startErr)
	}
	name := fmt.Sprintf("copy_%d", copies.Add(1))
	connect(t, url("postgres", superuserPassword, "postgres"),
		func(conn *pgx.Conn) { execute(t, conn, "CREATE DATABASE "+name+" TEMPLATE ledger") })

	admin, err := pgx.Connect(ctx, url("postgres", superuserPassword, name))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = admin.Close(ctx) })
	return database{name: name, admin: admin}
}

func connect(t *testing.T, to string, use func(*pgx.Conn)) {
	t.Helper()
	conn, err := pgx.Connect(context.Background(), to)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = conn.Close(context.Background()) }()
	use(conn)
}

func execute(t *testing.T, conn *pgx.Conn, sql string, args ...any) {
	t.Helper()
	tag, err := conn.Exec(context.Background(), sql, args...)
	if err != nil {
		t.Fatalf("%s: %v", sql, err)
	}
	if (tag.Update() || tag.Delete() || tag.Insert()) && tag.RowsAffected() == 0 {
		t.Fatalf("%s changed nothing, so the test would prove nothing", sql)
	}
}
