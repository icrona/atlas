# ADR-0003: One service per bounded context

- Status: Accepted
- Date: 2026-12-31

## Context

[The domain model](../02-domain-model.md) has five bounded contexts inside Atlas and one outside it, the bank. They
could be modules in one program or separate services.

For a team of one, a modular monolith is cheaper. It is the right first step for a real startup. This project is
different: it exists to exercise consistency across process boundaries (promise I5,
[the promises](../00-problem.md#the-promises)).

## Decision

Build five services, one per context, with the simulated bank outside.

| Service | How it differs in failure, scale and change |
|---|---|
| `ledger` | Strict rules, expected to change slowly |
| `payments` | Process logic, expected to change often |
| `webhook-dispatcher` | Talks to unreliable third parties, so its load and failures are isolated |
| `recon` | Batch work with bursts of memory use |
| `edge-api` | Carries traffic and authentication |

Two rules hold:

- No shared database.
- No shared domain library.

## Consequences

- Better: exactly-once effects must be solved for real, across processes.
- Better: each service fails, scales and changes on its own.
- Cost: more infrastructure.
- Cost: eventual consistency (some data catches up a moment later).
- Cost: contracts between services to manage.
- Cost: harder local development. Compose, contracts and tracing answer this.

## Alternatives considered

- **A modular monolith.** Cheaper. Not chosen because it would not exercise consistency across processes.
- **A finer split of pay-ins and payouts.** Not chosen: they share a language and transactions.
