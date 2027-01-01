# ADR-0017: Testing strategy and the invariant checker

- Status: Proposed
- Date: 2026-12-31

## Context

The [promises](../00-problem.md#the-promises), numbered I1 to I8, are about money and isolation. They must hold under
concurrency, duplicates and failures. A test that shares code with the system can share its bugs.

## Decision

| Level | What it does |
|---|---|
| Unit | Tests the domain with no containers |
| Property-based | Throws random sequences of entries at the ledger and asserts promises I1 to I4 |
| Integration | Runs against real PostgreSQL and Kafka in containers |
| Contract | Protobuf breaking-change check, OpenAPI diff |
| End-to-end | Journeys through the API, and through the console with Playwright. In `ci`, against two instances of every service. |
| Load | Measures the targets |
| Fault injection | Faults through `bank-sim` and by stopping containers |
| Drills on `kind` | Lose a PostgreSQL primary, a Kafka broker, a service instance or a node, cut an instance off from the network, and roll out under load. Each ends with the invariant checker. |
| Cut-off drill | Cuts an instance off in the middle of a posting. It checks that its locks are freed, in about 15 seconds (an estimate), and that a repeat with the same key has one effect. |
| Recovery across versions | In the rolling-update drill, one version finishes a saga step that another version claimed. It sends the stored request bytes unchanged. |
| Mutation | Checks that tests notice deliberate bugs in the domain cores of `ledger` and `payments` |
| Architecture | Fails the build on a forbidden dependency |
| Isolation | A cross-tenant test on every endpoint checks I8 |
| Sensitive data | Scans logs, span attributes, Kafka topics and webhook payloads for account-number patterns |

**The independent invariant checker** is a small separate program in `ops/invariant-checker`.

- It connects read-only to the databases after end-to-end, load and game-day runs. A game day is a planned session of
  injected faults.
- It uses the `checker` role in every database: read-only, and it sees the rows of every marketplace
  ([database roles](../03-architecture.md#46-database-roles)).
- It recomputes I1 to I7 from the stored rows, using none of the service code. I8 is about requests, not stored rows, so
  a test on every endpoint checks it instead.
- It fails the run on any violation.

It is an oracle (an independent judge of the right answer) that shares no code with what it checks.

**The cross-service check** is part of the checker. Every `payments` state that implies a ledger entry must have it, and
every such entry must have its state.

**What the checker cannot see: a lost commit.** A lost commit removes the entry, its postings and its stored answer
together, so what is left still balances. A separate check covers it.
- The load generator writes every command it saw acknowledged, with the returned ids, to a file outside the databases.
- After each failover drill the check confirms that each still exists and has its entries.

## Consequences

- Better: a bug in a service cannot hide the same bug in the check.
- Better: fast tests catch most faults, and the slow ones catch what they cannot.
- Cost: the checker repeats rules that the services also hold, and both must be kept up.
- Cost: the checker knows the table layouts, so schema changes can break it.
- Cost: the cross-service check must know which `payments` states imply which entries.
- Cost: mutation, load and end-to-end runs are slow.

## Alternatives considered

- **Assertions inside the services only.** Not chosen: they share the services' bugs.
- **End-to-end tests only.** Not chosen: slow, and blind to anything they do not exercise.
