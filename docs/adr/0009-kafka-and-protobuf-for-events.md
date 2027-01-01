# ADR-0009: Kafka and protobuf for events

- Status: Proposed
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
- Every event carries `aggregate_version`, a counter on the aggregate's row that grows with each state change. A
  consumer that keeps state per aggregate (the attention queue, `recon`) ignores an event older than the one it has
  applied. So a dead letter that is sent again late cannot reopen what a newer event closed.

Kafka is a log: it keeps messages after they are read.

**Brokers and copies.** A *broker* is one Kafka server.
- In `kind`, three brokers run under Strimzi (a Kubernetes operator for Kafka), each also a controller.
- Topics have three copies and need two in sync.
- Producers wait for all in-sync copies and are idempotent. So a publish that was acknowledged survives the loss of one
  broker, and publishing goes on with one broker down.
- With two brokers down, publishing stops and outbox rows wait.
- Locally and in `ci` there is one broker and one copy.

**Partitions.** Six per topic. The count is fixed at creation, because changing it would map keys to other partitions.
There is one consumer group per service, so the instances of a service share the partitions
([ADR-0021](0021-several-instances-of-every-service.md)).

**Retention** is 7 days. Dead-letter topics keep messages 30 days. A consumer can rebuild its tables from a topic only that far back. To rebuild further back it
reads the owning service's query API.

**Errors** in a consumer are of two kinds.
- A dependency error (database down, timeout, deadlock) is retried for ever with backoff while the consumer pauses.
- A permanent error (cannot be decoded, breaks the contract) is tried five times, then goes to the dead-letter topic.
- Any dead letter raises an alert at once.
- Unknown event types are skipped by design.
- After the cause is fixed, a *redrive* command publishes the dead letters to their topic again. See
  [failure behaviour](../05-operations-view.md#9-failure-behaviour).

**Schemas** only add within a topic version, and consumers ignore unknown fields. A breaking change is a new topic
version, published beside the old one until consumers have moved.

## Consequences

Better:
- A new consumer can rebuild the last 7 days from the topic.
- Order is kept per key.
- Consumer groups share the work of one topic.
- Breaking a schema fails the build.

Costs:
- Memory, on a tight budget: three brokers in the reference topology.
- Operational weight: topics, lag and dead letters need watching.

## Alternatives considered

- **A queue service only.** Not chosen: a new consumer cannot replay history.
- **A queue backed by PostgreSQL.** Not chosen: no replay for new consumers.
- **A schema registry.** Not now: schemas are compiled in. It can be added later if that stops being true.
