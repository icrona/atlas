# ADR-0019: PostgreSQL replication, failover and scaling

- Status: Accepted
- Date: 2026-12-31

## Context

[ADR-0011](0011-postgresql-per-service.md) gives each service its own database. One server holding them all is a single
point of failure. Money data must survive the loss of a server.

The design also leans on one assumption: **committed means durable**. A change that was acknowledged is still there
after the loss of a server. These rules depend on it:

- The outbox: state and the event to publish are saved in one transaction. A lost commit loses both, after the caller
  was told it succeeded.
- The inbox: a consumer commits its offset after its database transaction. A lost commit would not be read again.
- The sagas ([ADR-0008](0008-consistency-without-distributed-transactions.md)): each step saves what it did before the
  next begins. A lost step leaves the ledger and the services disagreeing.
- Idempotency: a repeated command finds the first answer. A lost answer lets it take effect twice.

On one server, this holds only while that server's disk survives. When a primary is lost, it needs a second copy that
was written before the commit was acknowledged.

PostgreSQL writes a commit to the primary's disk before it waits for a standby. So replication alone does not say what
happens to a commit whose wait was cut short. The application needs rules for that too.

## Decision

In the reference topology, CloudNativePG runs two clusters. A cluster is one primary and its standbys.

| Cluster | Databases | Servers |
|---|---|---|
| `pg-ledger` | `ledger` | One primary, two standbys |
| `pg-main` | `payments`, `edge`, `recon`, `webhooks`, and the identity provider's `keycloak` | One primary, two standbys |

- Replication is synchronous by quorum: method `any`, number 1, data durability `required`. A commit waits until one
  standby has it on disk. It waits even when no standby is there.
- **The guarantee: a commit that Atlas acknowledged is on two servers.** It survives the loss of any one server. The
  conditions: one server lost at a time, and the commit's wait was not cut short.
- A commit that was not acknowledged may or may not survive. Its outcome is unknown to the caller, who repeats with the
  same key.
- Three rules go with the guarantee. Atlas never cuts a commit short. "Already done" is said only after a barrier write
  (`confirmed_at`, on the ledger's answer or on a command row) has committed, which a standby must receive. Work that
  leaves Atlas starts from a lease that has committed, and the outbox relay marks a batch as taken and commits before
  it publishes. They are set out in
  [the architecture](../03-architecture.md#74-what-a-commit-guarantees).
- Unverified: whether a wait that is cancelled returns success with a warning. The rules do not depend on it. Milestone
  5 tests it.
- The operator promotes the standby that is furthest ahead. Services connect through the read-write Service, which
  follows the primary.
- Each service has a read-write pool and a read-only pool. Only list and explorer queries use the standbys. Everything
  that decides uses the primary. The read-only pools are sized separately, and their sizes are stated with the other
  [connections](../05-operations-view.md#8-reference-topology-on-kubernetes).
- **The lag check.** Before it uses a standby connection, an instance asks that standby how old its last replayed commit
  is. Over 5 seconds, it uses the primary, through the service's existing read-write pool. On an idle system this
  overstates the lag, which only moves a few reads to the primary.
- Every instance has a bounded pool. There is no connection pooler in version 1.
- `journal_entries` and `postings` are partitioned by month from the first migration, by entry id, which is
  time-ordered. A partitioned table cannot have a unique index without its partition key. So `entry_answers` and
  `bank_movements` hold the unique keys ([data model](../04-system-design.md#6-data-model)).
- Splitting the ledger across several primaries is described as a path and not built.
- `local` and `ci` have one server and no standby.
- Each cluster keeps a base backup and its write-ahead-log archive in object storage. In `kind` that is LocalStack's.
  Archive lag has a metric and an alert.

Details are in [the operations view](../05-operations-view.md#8-reference-topology-on-kubernetes).

## Consequences

Better:
- Losing any one server loses no commit that Atlas acknowledged, under the conditions above. This is a target, to be
  tested by a drill.
- A lost primary is replaced without a person. When its pod is killed, the target is that writes resume within 60
  seconds. When its node is lost, the time is measured and reported in milestone 5, with no target: Kubernetes must
  first notice the node, and how the operator handles a primary on an unreachable node is unverified.
- A primary cut off from both standbys cannot acknowledge a commit. The case of a cancelled wait is unverified (above),
  and Atlas's three rules do not depend on it.
- The ledger's disk and commit time are not shared with other databases.
- The standbys also serve list reads at little extra cost.

Costs:
- Every commit waits for a network round trip and a second disk write. The hot-account ceiling is at most one divided
  by the commit time ([ADR-0007](0007-double-entry-ledger-with-stored-balances.md)), so it drops.
- The target of 300 entries per second is for one PostgreSQL server, measured in milestone 2. Milestone 5 measures and
  reports the figure with a synchronous standby. No target is claimed for it. If it is far below, ADR-0007's choice is
  opened again.
- Six servers in place of one.
- Losing two servers of a cluster stops its writes. If the primary is one of them, the survivor may lack
  acknowledged commits, so a lost server is brought back or the clusters are restored.
- A restore loses what was acknowledged after the last archived write-ahead log. Both clusters go back to the same
  moment, the topics are recreated and recent outbox rows are published again
  ([the order of work](../05-operations-view.md#what-a-restore-loses-and-the-order-of-work)). Version 1 finds what
  the lost window left behind. It does not repair it.
- A failover fails the transactions in flight. Callers must retry with their keys. Advisory locks are lost, so leaders
  must be chosen again.
- Lists can be a few seconds behind.
- In `kind` the backups and the archive last only as long as the LocalStack container. A restore drill keeps it
  running. A real deployment would use durable object storage, separate from the cluster.
- While the archive cannot be reached, write-ahead log builds up on the primary's disk.
- `pg-main` is shared by five databases, so its failover affects four services and the identity provider at once.
- One case is still to be checked: a primary that keeps one standby but is cut off from the operator. The milestone 5
  drill has to show how the operator prevents two primaries there.

## Alternatives considered

- **Asynchronous replication.** Not chosen: an acknowledged commit could be lost, and the outbox, inbox and sagas all
  assume it cannot.
- **Two servers per cluster.** Not chosen: losing the standby forces a choice between stopping writes and risking loss.
- **A cluster per service.** Right for a real deployment. Too heavy for the reference machine.
- **A hand-built replication setup with a separate failover manager.** Not chosen: more to run than an operator.
- **A distributed SQL database.** Already rejected in [ADR-0011](0011-postgresql-per-service.md).
- **A connection pooler now.** Not chosen: pools are small enough without one, and a pooler in transaction mode cannot
  hold the session locks the leaders use.
