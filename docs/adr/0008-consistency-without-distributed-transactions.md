# ADR-0008: Consistency without distributed transactions

- Status: Accepted
- Date: 2026-12-31

## Context

One instruction can touch several service databases, Kafka and a bank. No transaction covers them all. Requests and
messages can be repeated, and a process can die between any two steps. Each instruction must take effect once (I5).

## Decision

There is no two-phase commit. Instead:
- Idempotent synchronous commands where an immediate yes or no is needed.
- A transactional outbox for facts: the event is stored with the state change and published afterwards, by one relay
  at a time per service so that order per key holds.
- Idempotent consumers with an inbox.
- Sagas (processes made of local transactions) orchestrated by Payments. A compensation is a new journal entry, never
  an undo.
- The state is saved after the ledger has answered. A step that is repeated gets the same entry for the same key.
- Before calling the ledger, a step claims its aggregate, so two different steps cannot both post for it.

The six layers that make a repeat harmless are in [the system design](../04-system-design.md#2-exactly-once).

## Consequences

Better:
- Each service commits alone and stays available when others are slow.
- A crash is repaired by running the step again.

Costs:
- Eventual consistency is visible: a payment shows `HELD` a moment after the entry is posted.
- There are more states, and claims that a recovery scheduler must finish.
- Reconciliation jobs are needed.

## Alternatives considered

- **XA (two-phase commit) transactions.** Not chosen: Kafka, PostgreSQL and a bank cannot share one.
- **Writing to the database and the broker separately.** Not chosen: events are lost or invented.
- **Choreography only,** where services react to events with no coordinator. Not chosen: the payout process becomes
  hard to see and operate.
- **Change data capture for the outbox.** Good, but a heavy extra component. The polling relay can be swapped for it
  later.
