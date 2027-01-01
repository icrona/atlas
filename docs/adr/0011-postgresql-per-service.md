# ADR-0011: PostgreSQL per service

- Status: Accepted
- Date: 2026-12-31

## Context

Each bounded context owns its data. The ledger depends on precise locking and SQL. The project runs on a laptop with
little memory.

## Decision

- PostgreSQL for every service.
- One database per service, used by that service alone.
- Locally and in `ci`, one server holds the five databases, with no standby. It also holds the identity provider's
  own database, `keycloak`, which no Atlas service reads.
- In `kind` there are two replicated clusters: `pg-ledger` for `ledger`, and `pg-main` for the other four and
  `keycloak`. Replication, failover and scaling are in [ADR-0019](0019-postgresql-replication-failover-and-scaling.md).
- A service connects with its own roles and no other service's.
- Every service has a migrator role, which owns the schema and is used only by the migration job, and at least one role
  it runs as.
- `ledger` and `payments` have four roles: the migrator, a tenant role limited to one marketplace by row-level security,
  a platform role for named paths with no single marketplace, and `checker`
  ([database roles](../03-architecture.md#46-database-roles),
  [ADR-0014](0014-identity-tenancy-and-isolation.md)).
- `checker` is present in every database. It is read-only, sees every marketplace and is used only by the invariant
  checker.
- Java: jOOQ for SQL-first typed queries with explicit locking, and Flyway for plain SQL migrations.
- Go: pgx with sqlc for generated typed queries, and goose for migrations.
- No object-relational mapper.
- No cross-database queries or foreign keys.
- Timeouts bound what a vanished instance can hold. For service roles: 10 s idle in a transaction, 2 s waiting for a
  lock. On request paths, 5 s for one statement, never on `COMMIT`. The server probes idle connections. The full table
  is in [the architecture](../03-architecture.md#75-timeouts-that-bound-a-silent-failure).
- Schema changes follow [expand, migrate, contract](../05-operations-view.md#database-changes).
- Versions are pinned in milestone 1.

## Consequences

Better:
- The SQL and the locks that matter are visible in the code.
- A service cannot read another's tables, so context boundaries hold.
- One database technology to learn and operate.

Costs:
- More mapping code by hand.
- Data needed from another context must be copied through events or asked for by API.
- One local server is a shared point of failure and load.
- In `kind`, four services and the identity provider still share `pg-main`. A real deployment would give each its own
  cluster.

## Alternatives considered

- **An object-relational mapper.** Not chosen: it hides the locking and SQL that matter most in a ledger.
- **One shared database.** Not chosen: it breaks the context boundaries.
- **A distributed SQL database or a purpose-built ledger database.** Not chosen: the aim is to show the mechanics on a
  familiar database.
