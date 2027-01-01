# ADR-0020: Kubernetes as the reference runtime

- Status: Accepted
- Date: 2026-12-31

## Context

Atlas has to stay correct when an instance, a node or a database primary is lost. A reader should be able to see that
happen. Docker Compose with one of everything cannot show it.

The project still needs a developer loop that starts in seconds and fits a laptop with an 8 GB Docker limit. Nothing
is hosted, so whatever shows the redundancy must run on one laptop or one CI runner.

## Decision

Two runtimes, one set of images.

| Environment | Runs on | Shape |
|---|---|---|
| `local` | Docker Compose | One instance of each service, one PostgreSQL server, one Kafka broker |
| `ci` | Docker Compose on a runner | As `local`, with two instances of every Atlas service from milestone 3 |
| `kind` | Kubernetes, four nodes on one runner | The reference topology |

In `kind`:

- Kubernetes manages the service containers: placement, restarts, health checks, rollouts, discovery and configuration.
- There are one control-plane node and three worker nodes. Members of one service or cluster are spread over nodes.
- Each Atlas service is a Deployment with two instances, a disruption budget and a rolling update. The spread rule holds
  for two instances: with four `edge-api` instances on three workers, one node holds two.
- A new instance counts as available only after a minimum ready time (15 seconds, an estimate). How quickly a client
  sees a new address is unverified: milestone 5 measures it and sets the minimum ready time above it.
- CloudNativePG runs PostgreSQL ([ADR-0019](0019-postgresql-replication-failover-and-scaling.md)). Strimzi runs three
  Kafka brokers ([ADR-0009](0009-kafka-and-protobuf-for-events.md)).
- Migrations run as a Job per service before the rollout.
- Liveness checks the process only. Readiness checks that the instance can serve: its database is reachable and the
  schema version is at or above the lowest version its image needs. So old instances stay ready after the migration
  Job, and a rollback works.
- LocalStack, `bank-sim` and Keycloak (the identity provider) run once, on one worker node that the drills never drain
  or kill.
- The Ingress controller and the metrics server also run once.
- The run is nightly and on demand, with failover and rollout drills
  ([ADR-0016](0016-delivery-with-github-actions-compose-and-kind.md)).

**The limit of kind.** Its nodes are containers on one machine. It shows the mechanics and the behaviour when an
instance, a node or a primary is lost. It cannot show the loss of a machine, a zone or a region. Performance figures
taken on it are pessimistic for CPU and optimistic for the network.

The layout is in [the operations view](../05-operations-view.md#8-reference-topology-on-kubernetes).

## Consequences

Better:
- Failover, rolling updates and spread can be run and watched.
- Health checks, graceful stop and configuration have to be right, not just described.
- The operators carry the failover logic.
- No hosting bill.

Costs:
- Two ways to run the system must be kept working: Compose and Helm. A change to configuration has to reach both.
- A fault that only appears in the reference topology is found by the nightly run, not by the pull request.
- Helm charts and two operators to learn and upgrade.
- The full topology does not fit on an 8 GB laptop. A small values file runs one of each, without redundancy.
- The runner's memory and 14 GB disk limit what fits. The memory figure is an estimate and image sizes are not yet
  measured.
- `bank-sim`, Keycloak, LocalStack, the Ingress controller and the metrics server stay single, so their loss is not
  covered.
- LocalStack stands in for services a cloud provider keeps redundant itself. It keeps no state across a restart, so
  losing it is a reset (wipe and seed), not a failover. The database backups go with it.

## Alternatives considered

- **Compose only.** Not chosen: it cannot show failover, rollout or spread.
- **Kubernetes for the developer loop too.** Not chosen: too slow and heavy on a laptop.
- **A managed cluster in a cloud.** Not chosen: a bill, and nothing here is hosted.
- **StatefulSets written by hand in place of operators.** Not chosen: failover logic would have to be written and
  trusted.
