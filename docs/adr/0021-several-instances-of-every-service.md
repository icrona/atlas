# ADR-0021: Several instances of every service

- Status: Accepted
- Date: 2026-12-31

## Context

One instance of a service is a single point of failure, and replacing it is an outage. Running two raises new
questions. Which instance runs a scheduled job? How do two instances avoid doing the same work? How are calls spread?

The answers must work the same on Docker Compose and on Kubernetes
([ADR-0020](0020-kubernetes-as-the-reference-runtime.md)).

## Decision

Every Atlas service runs as two instances in `ci` and in the reference topology. The full rules are in
[the architecture](../03-architecture.md#7-running-as-a-distributed-system).

- Any instance can serve any request. No session state, no sticky routing.
- Shared state lives in the service's database, in Kafka or in the key-value store.
- Jobs that must run once at a time have a leader: the outbox relay, the trial-balance check, the missing-statement
  check, retention, creating journal partitions, any balance snapshot and `edge-api`'s job that finishes a `PENDING`
  marketplace. The leader holds a PostgreSQL advisory lock on its own session. Others try every 5 seconds.
- Work that instances share is taken with `SELECT ... FOR UPDATE SKIP LOCKED`, one row at a time, and leased
  ([work shared between instances](../04-system-design.md#work-shared-between-instances)). Two instances never work on
  the same row at the same time.
- Leases: bank send 30 s, enquiry 30 s, webhook attempt 30 s, statement match 10 minutes (renewed while it runs), claim
  recovery and break recovery 60 s. Each is longer than the timeout of the work it covers. A result is saved only if the
  lease is still the worker's own, so a late result never overwrites a newer one.
- Each service has one consumer group. The inbox drops repeats after a rebalance.
- Leases, expiry and every decision about money use the database's clock.
- An instance is ready when its database is reachable and the schema version is at or above the lowest version its
  image needs.
- On a stop signal an instance fails readiness, takes no new work, finishes what it holds and exits within 25 seconds.
- Calls between services carry a deadline (3 seconds from `edge-api`).
- A call is retried at one place only: by `edge-api`, once, only on "unavailable", with jitter. `payments` does not
  retry its call to `ledger` inside a request; the saga's recovery does. In any 10 seconds, a client may retry at most
  10 percent of its calls or 3 calls, whichever is greater.
- Internal Services are headless and gRPC clients balance round robin. A client resolves the name again when a
  connection closes, and waits at most 2 seconds before reconnecting. A server ends a connection after 5 minutes at
  most.
- A new instance counts as available only after a minimum ready time (15 seconds, an estimate). Milestone 5 measures
  how quickly a client sees a new address, which is unverified, and sets the minimum ready time above it.
- Each instance caps its requests in flight. Above the cap it answers with a status that is not retried:
  `RESOURCE_EXHAUSTED` in gRPC, 503 with `Retry-After` at the public API.
- [Timeouts](../03-architecture.md#75-timeouts-that-bound-a-silent-failure) on the database, on clients and on pools
  bound what an instance that vanished can hold. A lock or a leader lock it held is freed in about 15 seconds (an
  estimate).
- The Ingress controller, the metrics server, LocalStack, Keycloak and `bank-sim` are not Atlas services and run once.
- Calls to the bank have timeouts and a circuit breaker.

### Why coordination goes through the database

- The locks sit next to the data they guard. A job that cannot reach the database cannot keep its lock and cannot
  change the data.
- There is no second system that can disagree with the database about who leads.
- It works the same on Compose and on Kubernetes.
- It adds nothing to run.

A leader lock does not survive a failover, because advisory locks live in the server's memory. Leaders are then chosen
again. The work is idempotent, so a short overlap would do no harm.

## Consequences

Better:
- Losing one instance fails no journey. This is a target, to be tested by a game day.
- A rolling update can replace instances while the other serves. The target is no failed request, counted at the edge
  by a client that does not retry. Internal calls may use their one retry.
- The concurrency rules are exercised on every pull request from milestone 3, not only in failure.

Costs:
- Every job must be idempotent, and every queue needs leases and a tested recovery.
- Coordination adds load and connections to the database. When a primary is down, leader jobs stop.
- A leased row waits for its lease to end after a crash.
- Order holds only per key. A rebalance can deliver a message twice.
- Client-side balancing and connection recycling have to be set up and tested.
- A circuit breaker's state and the in-flight cap are per instance. The bank and the database see the sum of them.
- More memory, in `ci` and in the reference topology
  ([operations view](../05-operations-view.md#8-reference-topology-on-kubernetes)).

## Alternatives considered

- **One instance per service with restart.** Not chosen: a restart is an outage, and rollouts need two.
- **Leader election through the Kubernetes API.** Not chosen: it ties correctness to the orchestrator and does not
  exist on Compose.
- **A lock service, such as a key-value store with leases.** Not chosen: a second system that can disagree with the
  database about who leads.
- **Giving each job to the owner of a Kafka partition.** Not chosen: a job would then depend on the broker, and a
  rebalance would move it while the database still shows work in hand.
