# ADR-0023: Shared technical libraries

- Status: Proposed
- Date: 2027-01-02

## Context

Milestone 3a adds a second Java service that needs an outbox relay, leader locks and the check of internal tokens. Three
Go services will need the inbox, and two of them sign tokens. This code is hard to get right: an error loses an event,
applies one twice or accepts a forged caller. Copies of it would drift apart.

[ADR-0003](0003-one-service-per-bounded-context.md) forbids a shared domain library. It says nothing about technical
code.

## Decision

Shared technical code lives in `libs/java` and `libs/go`.

| Part | Java | Go |
|---|---|---|
| Outbox relay, with the leader lock it runs under | `ledger`, `payments` | `recon` |
| Inbox: consumer loop, dropping repeats, dead letters | No consumer yet | `edge-api`, `recon`, `webhook-dispatcher` |
| Signing and verifying internal tokens | `ledger` verifies; `payments` does both | `edge-api` signs; `recon` does both; `webhook-dispatcher` verifies |
| Trace propagation: storing a trace context and continuing it | `ledger`, `payments` | All three |

- **Never domain code.** No aggregate, no money, no state of a payment, no event type, no role list, no allow-list. A
  service passes these in.
- **A library may not import a service**, and no generated contract code either.
- In a service, only adapters and the wiring may import a library. `domain` and `application` may not.
- A library owns no table. The service's migrations create `outbox` and `inbox`, and its adapter holds the SQL.
- A part is added with its first user, not before.
- `libs/java` is one Gradle project and `libs/go` one Go module, in this repository. They are built from source with the
  service and have no version of their own.
- `ops/invariant-checker` may not import them ([ADR-0017](0017-testing-strategy-and-the-invariant-checker.md)): it
  shares no code with what it checks.

**Enforced in CI.** A broken rule fails the build.

- Java: ArchUnit tests, in `libs/java` and in each service. The Gradle project of the library depends on no service.
- Go: the import-boundary rule of the linter, in `libs/go` and in each module.
- Each rule has a fixture with a wrong import, which must be refused, as the boundary rules of the services have.

## Consequences

- Better: one relay and one token check to review, test and fix.
- Better: crash tests of the relay and the inbox are written once per language.
- Cost: a change to a library rebuilds and tests every service that uses it. `tools/changed-areas.sh` must know this.
- Cost: an error in a library reaches several services at once.
- Cost: two languages, so the token rules exist twice. Shared test vectors keep them equal.
- Risk: domain code creeps in. The import rules cannot see all of it, so a review must.

## Alternatives considered

- **Copy the code into each service.** Not chosen: a fix in one copy is easily missed in another, and these are the
  parts where that loses money or trust.
- **Publish versioned packages.** Not chosen: one repository and one release need no versions, and services on different
  versions would be a new problem.
- **A framework or a sidecar for messaging and identity.** Not chosen: more to run, and it hides what this project is
  meant to show.
- **One shared library that also holds money and identifiers.** Not chosen: it ties the contexts together, which
  ADR-0003 rules out. The shape of money is shared through `contracts/`.
