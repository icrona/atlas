# libs/java

Shared technical code of the Java services ([ADR-0023](../../docs/adr/0023-shared-technical-libraries.md)). It holds no
domain code and owns no table. It is built from source with the service that uses it (Gradle project `:libs-java`).

| Package under `dev.atlas.libs` | Holds | The service gives |
|---|---|---|
| `token` | Signing and verifying internal tokens, reading keys, the rules about development keys | Its audience, the keys it trusts, its allow-list |
| `leader` | Leader locks: advisory locks on a session of their own | The job numbers and the session's name |
| `outbox` | The relay and its Kafka producer | The table, as `OutboxTable`, and each row's key and event name |
| `trace` | Continuing a trace from a stored `traceparent` | |

## The outbox relay

What it does is in [the system design](../../docs/04-system-design.md#the-outbox). In short:

- It takes at most 100 unpublished rows in `seq` order. The service's `take` commits `taken_at` before it returns.
- It never looks at `taken_at` to choose rows. A row that a dead relay had taken is taken again.
- It sends them in order. A second event of one key waits for the first to be acknowledged.
- It marks only the rows before the first one that failed. Then it closes the producer, so nothing it still held goes
  out later.
- A mark that fails is tried again before the next rows are taken. Acknowledged rows are not sent again by the same
  instance.
- After any failure, each row waits for the one before, until a pass succeeds. A broker can fail a whole batch for one
  record, and this finds the record.
- The producer is idempotent and waits for all in-sync copies. With nothing to send, it waits 200 ms.
- Broker and database errors are retried for ever, from 200 ms doubling to 5 seconds.
- A row that can never be sent stops the relay at that row, with an `ERROR` line: too large, refused as invalid, or one
  the service cannot read. It is tried again, doubling to 1 minute.
  - The producer refuses a record above its own limit of 1 MB at once, so nothing behind it goes out.
  - When only the broker refuses it (a lower limit on the topic), rows of other keys behind it may go out once, in the
    first pass. They are not marked.
- Each record has the headers `atlas-event-id`, `atlas-event-type` and `traceparent`. The row's stored trace is current
  while the record is sent, so the Java agent's own `traceparent` continues it. The agent writes the id of its own
  publish span there.
- It runs on the leader only. An instance that does not lead asks again later. The leader asks again before each further
  wait inside a batch.

## Rules

- A library imports no service, and no generated contract code. A test fails the build otherwise, and the Gradle project
  may depend on no other project.
- In a service, only adapters and the wiring import it.

## Build and test

From the repository root: `make test-java`, `make lint-java`, and `make mutation` (the token rules, 85 % at least). The
tests need Docker.
