# ADR-0011: PostgreSQL per service

- Status: Accepted
- Date: 2026-12-31

## Context

Each bounded context owns its data. The ledger depends on precise locking and SQL. The project runs on a laptop with
little memory.

## Decision

- PostgreSQL for every service.
- One database per service, used by that service alone. Locally, one server holds the five databases.
- A service connects with its own roles and no other service's. It may hold more than one where privileges differ:
  `ledger` has a role for migrations, a role for posting entries and a role for queries
  ([ADR-0014](0014-identity-tenancy-and-isolation.md)).
- Java: jOOQ for SQL-first typed queries with explicit locking, and Flyway for plain SQL migrations.
- Go: pgx with sqlc for generated typed queries, and goose for migrations.
- No object-relational mapper.
- No cross-database queries or foreign keys.
- Schema changes follow expand, migrate, contract: add the new shape, move to it, then remove the old one, each in its
  own release.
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

## Alternatives considered

- **An object-relational mapper.** Not chosen: it hides the locking and SQL that matter most in a ledger.
- **One shared database.** Not chosen: it breaks the context boundaries.
- **A distributed SQL database or a purpose-built ledger database.** Not chosen: the aim is to show the mechanics on a
  familiar database.
