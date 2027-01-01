# ADR-0010: Hexagonal architecture enforced in CI

- Status: Accepted
- Date: 2026-12-31

## Context

The rules about money should be readable and testable without a database, a broker or a framework. A layout that is
only a convention erodes over time.

## Decision

Use hexagonal architecture (ports and adapters). Dependencies point one way: adapters → application → domain. The
domain depends on nothing. [The architecture](../03-architecture.md) shows the layout and the views.

| Services | Layout | Enforced by |
|---|---|---|
| `ledger`, `payments` | Packages `domain`, `application`, `adapter.in.*`, `adapter.out.*`, `config` | ArchUnit tests that fail the build |
| `edge-api`, `recon`, `webhook-dispatcher` | `internal/domain`, `internal/app`, `internal/adapter/...`, `cmd/<service>/main.go` | An import-boundary rule in the Go linter that fails the build |

Apply it in proportion:

- `ledger` and `payments` use full tactical domain-driven design: aggregates, repositories as ports, domain events.
- The Go services keep ports and adapters with plain structs and skip the ceremony.
- `bank-sim` is a simple layered program with no hexagon.

In `ledger` and `payments`, the database is reached through a tenant unit of work or a platform unit of work
([database roles](../03-architecture.md#46-database-roles)). The architecture rules allow the platform one only in a
named list of use cases.

## Consequences

- Better: domain tests run in milliseconds with no containers.
- Better: adapters such as the bank client can be swapped or faked.
- Cost: more files and indirection in the two core services.

## Alternatives considered

- **A layered design with framework annotations in the domain.** Not chosen: the domain then depends on the framework.
- **The full pattern everywhere, including the simulator.** Not chosen: ceremony with no benefit.
