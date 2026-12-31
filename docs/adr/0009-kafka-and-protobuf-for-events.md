# ADR-0009: Kafka and protobuf for events

- Status: Accepted
- Date: 2026-12-31

## Context

Services must learn of facts from each other without calling each other. `recon` builds its own table of bank postings
from ledger events, and a consumer like it must be able to rebuild that table from history.

## Decision

- Apache Kafka carries domain events.
- Schemas are protobuf, in `contracts/`, with lint and breaking-change checks.
- Topics, keys, dead-letter topics and the event envelope are in
  [the system design](../04-system-design.md#7-event-topology).
- SQS is used only where the cloud itself produces events (S3 notifications).
- Exactly-once delivery is not relied upon. Consumers are idempotent.

Kafka is a log: it keeps messages after they are read.

## Consequences

Better:
- A new consumer can rebuild its tables from history, within the retention of the topic.
- Order is kept per key.
- Consumer groups share the work of one topic.
- Breaking a schema fails the build.

Costs:
- Memory, on a tight local budget.
- Operational weight: topics, lag and dead letters need watching.

## Alternatives considered

- **A queue service only.** Not chosen: a new consumer cannot replay history.
- **A queue backed by PostgreSQL.** Not chosen: no replay for new consumers.
- **A schema registry.** Not now: schemas are compiled in. It can be added later if that stops being true.
