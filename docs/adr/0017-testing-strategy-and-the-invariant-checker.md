# ADR-0017: Testing strategy and the invariant checker

- Status: Accepted
- Date: 2026-12-31

## Context

The [promises](../00-problem.md#the-promises) are about money. They must hold under concurrency, duplicates and
failures. A test that shares code with the system can share its bugs.

## Decision

| Level | What it does |
|---|---|
| Unit | Tests the domain with no containers |
| Property-based | Throws random sequences of entries at the ledger and asserts I1 to I4 |
| Integration | Runs against real PostgreSQL and Kafka in containers |
| Contract | Protobuf breaking-change check, OpenAPI diff |
| End-to-end | Journeys through the API, and through the console with Playwright |
| Load | Measures the targets |
| Fault injection | Faults through `bank-sim` and by stopping containers |
| Mutation | Checks that tests notice deliberate bugs in the domain cores of `ledger` and `payments` |
| Architecture | Fails the build on a forbidden dependency |

**The independent invariant checker** is a small separate program in `ops/invariant-checker`.

- It connects read-only to the databases after end-to-end, load and game-day runs.
- It recomputes I1 to I7 from the raw rows, using none of the service code.
- It fails the run on any violation.

It is an oracle (an independent judge of the right answer) that shares no code with what it checks.

## Consequences

- Better: a bug in a service cannot hide the same bug in the check.
- Better: fast tests catch most faults, and the slow ones catch what they cannot.
- Cost: the checker repeats rules that the services also hold, and both must be kept up.
- Cost: the checker knows the table layouts, so schema changes can break it.
- Cost: mutation, load and end-to-end runs are slow.

## Alternatives considered

- **Assertions inside the services only.** Not chosen: they share the services' bugs.
- **End-to-end tests only.** Not chosen: slow, and blind to anything they do not exercise.
