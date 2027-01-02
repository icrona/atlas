# Operations view

> Status: design. As of milestone 2, these parts are built: traces, metrics and logs from `edge-api` and `ledger` into
> Tempo, Prometheus and Loki, shown in Grafana; the ledger's scheduled-job metrics; the Compose stack; and the
> pull-request, mutation-testing and code-scanning workflows. Milestone 3a adds `payments`, so far with the
> registration of marketplaces and sellers. Dashboards, alerts, service-level objectives, runbooks, releases,
> Kubernetes, replication and backups are not built yet.

How will Atlas be watched, built, released and run? This page covers observability (what the system reports about
itself), delivery, the runtime, behaviour in failure and backups. The decisions are in
[ADR-0015](adr/0015-observability-with-opentelemetry-and-grafana.md),
[ADR-0016](adr/0016-delivery-with-github-actions-compose-and-kind.md),
[ADR-0019](adr/0019-postgresql-replication-failover-and-scaling.md),
[ADR-0020](adr/0020-kubernetes-as-the-reference-runtime.md),
[ADR-0021](adr/0021-several-instances-of-every-service.md) and
[ADR-0022](adr/0022-console-sign-in-with-a-second-factor.md).

## 1. Observability pipeline

```mermaid
flowchart LR
    SVC["Services and bank-sim<br/>OpenTelemetry SDK or agent"]
    COL["OpenTelemetry Collector"]
    TEMPO["Tempo<br/>traces"]
    PROM["Prometheus<br/>metrics"]
    LOKI["Loki<br/>logs"]
    GRAF["Grafana<br/>dashboards and alert rules"]
    SINK["Local webhook sink"]
    RUN["Runbooks in ops/"]

    SVC -->|"OTLP"| COL
    COL --> TEMPO
    COL --> PROM
    COL --> LOKI
    TEMPO --> GRAF
    PROM --> GRAF
    LOKI --> GRAF
    GRAF -->|"alert"| SINK
    GRAF -.->|"each alert links to one"| RUN
```

OTLP is the OpenTelemetry protocol for sending telemetry. Dashboards, alert rules and the Collector configuration are
code in `infra/observability/`.

Who may read the telemetry:

- Grafana signs in through the identity provider and needs an operator role.
- Prometheus, Loki and Tempo are not exposed outside the cluster or the Compose network.

## 2. What is measured

### Traces

Someone must be able to follow one request across every hop, and one payment across its whole life.

**One request.**

- Every request to `edge-api` starts a trace. The trace id is returned in the `X-Trace-Id` response header, and every
  error body carries it as `trace_id`, so a marketplace can quote it.
- A `traceparent` header sent by a caller is not used as the parent. `edge-api` records it as a link (a pointer from
  one trace to another). A caller cannot choose Atlas's trace ids.
- W3C trace context travels in REST, gRPC and Kafka headers.
- Calls to the bank and webhook requests to a marketplace carry it too. A webhook also carries the event id.
- A bank notification and a statement file each start a new trace, because the bank does not carry Atlas's.

**Work that happens later.** The trace context is stored with the work, so the hop is not lost.

| Work | Where the context is stored |
|---|---|
| An event waiting to be published | The outbox row |
| A saga step between claim and save | The claim's `claim_context` |
| A bank instruction waiting to be sent or enquired about | The bank instruction row |
| A webhook delivery | The delivery row |
| A break being resolved | The break's resolution request |

- The first attempt continues the stored trace. One trace then shows the API call, the ledger entry, the event and the
  first webhook attempt.
- A later attempt (a retry, claim recovery, an enquiry) starts a new trace that links to the original. A trace does not
  grow for hours.

**One payment.** A payment lives for days and is made of many traces: the request that created it, the bank
notification, the release, the statement. They are tied together in three ways.

- Every span carries the marketplace id and the ids it concerns as attributes: payment id, payout id, refund id, bank
  reference, entry id, statement id, break id, event id. Searching Tempo for a payment id returns every trace of its
  life.
- Records keep the trace id that produced them: state changes, the audit trail, journal entries and attention items.
  The payment timeline in the console links each step to its trace.
- Every log line carries the trace id and the span id.

Other rules:

- Traces are kept 7 days. The trace ids on records outlive them: after that the records are the trail.
- Nothing is sampled out in `local`, `ci` or `kind`. A real deployment would sample, and keep every error.
- The latency histograms carry exemplars (a sample trace id attached to a measurement), so a slow bucket on a dashboard
  leads to a trace.
- Trace context carries no tenant decision. The tenant comes only from the credential and the internal token.
- An end-to-end test will assert that one release produces one trace from `edge-api` to the first webhook attempt, and
  that searching by payment id returns the traces of its whole life.

### Metrics

| Group | Metrics |
|---|---|
| Every endpoint | Request rate, errors, duration |
| Runtime and plumbing | Runtime metrics, Kafka consumer lag, outbox age, database pool |
| Payments and payouts | Payments by state, payouts by state, `atlas_payin_hold_seconds`, age of the oldest `UNKNOWN` instruction (a request to the bank to move money), age of the oldest claim (the mark a step puts on a record while it works) |
| Money checks | Open breaks and their age, `SUSPENSE` balance (money whose owner is not yet known), the [three shortfall figures](#the-shortfall-figures), `atlas_trial_balance_difference_minor` (must always be zero) |
| Webhooks | Success rate, `atlas_webhook_first_attempt_seconds` |
| Dead letters | Depth of each dead-letter topic and queue |
| Redundancy and shared work | The seven metrics in the next table |

A *standby* is a PostgreSQL server that holds a copy of the *primary*, the server that takes the writes. An *instance*
is one running copy of a service. A *leader* is the instance that currently runs a job that only one may run. A row is
*leased* when one instance has taken it to work on for a limited time.

| Metric | What emits it |
|---|---|
| Standby lag: how far each standby is behind its primary, in seconds | A metrics exporter beside each PostgreSQL cluster, reading the server's replication statistics |
| Commit latency on the ledger primary | `ledger`, timing each commit |
| Archive lag: age of the oldest write-ahead log not yet archived | A metrics exporter beside each PostgreSQL cluster |
| Number of in-sync copies of each Kafka partition | The Kafka brokers |
| Age of the oldest leased row, per work queue | The service that owns the queue |
| Age of the oldest claim (also listed above) | `payments` |
| Changes of leader lock holder, per job | Each instance, when it takes or loses a lock |

#### The shortfall figures

A shortfall is money Atlas cannot account for to an owner. The `SUSPENSE` balance alone does not show it, so `recon`
exposes three figures:

- The total of open unmatched credits (money received whose owner is not yet known).
- The total of open unmatched debits (money that left the bank with no instruction to explain it).
- The write-off net: the net of write-offs not cancelled by a restore. A write-off is a correction that books a bank
  difference against `SUSPENSE`. Here a restore is the credit restore or debit restore that brings the written-off
  movement back.

`SUSPENSE` must equal credits minus debits plus the write-off net. A difference is a defect.

`recon` asks `payments` for the first two totals (`GetSuspenseTotals`) and reads the `SUSPENSE` balance from the
ledger. The figures are compared only when no claim on a bank credit or bank debit is open and `recon` has read the
ledger's events up to that moment. An alert fires if no comparison has completed for 15 minutes.

### Logs

- Structured JSON, with trace id and marketplace id.
- No personal data. Request and response bodies are never logged. The rules are in
  [the threat model](06-threat-model.md#sensitive-data).
- Sign-in events (success, failure, a second factor added) come from the identity provider's event log. They are
  collected with the logs. So are its records of role grants and of second factors reset or removed.
- Sign-in events are the one exception on personal data: as security records they say who signed in and from which
  address.

## 3. Service-level objectives

A service-level objective is a target the service is measured against.

Nothing is hosted, so an objective is judged over a run, not over a month. A run is a load test, a game day (a planned
session where faults are injected on purpose) or the nightly run. The alert rules are written as they would be for a
hosted service, with short windows of 5 minutes and 1 hour, so that a game day can trip them.

*Burn rate* is how fast the error budget is being spent. The error budget is the share of requests allowed to miss the
target.

| Objective | Metric | Emitted by | Alert when | Runbook (planned, in `ops/`) |
|---|---|---|---|---|
| Create-payment availability 99.9 % | Request count by route and status | `edge-api` | Burn rate over 5 minutes and 1 hour | `create-payment-availability` |
| Create-payment latency, 99th percentile under 300 ms ([targets](01-scope.md#targets)) | Request duration histogram | `edge-api` | Same | `create-payment-latency` |
| Bank notification to money held, 99 % under 1 second | `atlas_payin_hold_seconds`: from the time `edge-api` received the notification to the payment becoming `HELD` | `payments` | Same | `payin-hold` |
| First webhook attempt, 99 % under 5 seconds | `atlas_webhook_first_attempt_seconds`: from the event's time to the first attempt | `webhook-dispatcher` | Same | `webhook-first-attempt` |
| Books balance | `atlas_trial_balance_difference_minor`, computed every 60 seconds, and the time of the last run | `ledger`, by a scheduler | Not zero once, or no run for 5 minutes | `books-balance` |

Further alerts, each with its own runbook:

| Alert when |
|---|
| The oldest unpublished outbox row is more than 60 seconds old |
| Consumer lag is growing |
| Any dead letter, at once: a message in a dead-letter topic or queue |
| An instruction has been `UNKNOWN` for 15 minutes |
| An instruction is still `RESERVED`, `SUBMITTED` or `UNKNOWN` 24 hours after its money was reserved |
| A claim is older than 5 minutes |
| The next month's journal partition is missing |
| A break has been open for more than 24 hours |
| A break has been `RESOLVING` (a resolution has started and not finished) for more than 5 minutes |
| A balance difference is open: the statement's closing balance is not explained |
| Standby lag is over 5 seconds |
| A standby is lost |
| A Kafka broker is lost |
| Archive lag is over its limit, which is set in milestone 5 |
| No statement for a date has arrived by 10:00 the next day |
| `SUSPENSE` is below zero (at once), or not zero for 24 hours |
| `SUSPENSE` does not equal unmatched credits minus unmatched debits plus the write-off net (at once) |
| An unmatched debit has been open for 24 hours, unless the write-off of a settle cancelled it |
| No comparison of the shortfall figures has completed for 15 minutes |
| The ledger answers `BANK_REFERENCE_ALREADY_RECORDED` to a step that is not for a statement line |
| The write-off net changes |
| An operator binds an admin to a marketplace that already has an API key |
| An operator unbinds a marketplace's last admin |
| A role is granted to a user (from the identity provider's event log) |
| A user's second factor is reset or removed (from the identity provider's event log) |
| Five failed operator sign-ins in five minutes |
| A second factor is added to an operator |

## 4. Delivery pipeline

Development is trunk-based. All work lands through pull requests with one required check.

```mermaid
flowchart TB
    PR["Pull request"]
    CHK["Jobs chosen by changed paths,<br/>then one required check: gate"]
    MAIN["Merge to main"]
    IMG["Build images, tag with commit"]
    REG["GitHub Container Registry"]
    NIGHT["Nightly run"]
    TAG["Version tag"]
    REL["Versioned images, SBOM,<br/>provenance, GitHub Release"]
    PAGES["GitHub Pages<br/>documents and reports"]

    PR --> CHK
    CHK --> MAIN
    MAIN --> IMG
    IMG --> REG
    MAIN --> NIGHT
    MAIN --> TAG
    TAG --> REL
    REL --> REG
    MAIN --> PAGES
```

SBOM means software bill of materials: the list of what is inside an image.

| Stage | What runs | Needs the LocalStack token |
|---|---|---|
| Pull request | Java build and unit tests | No |
| | Java integration tests (Testcontainers) | Only those that start LocalStack |
| | Go build, tests and lint | Only tests that start LocalStack |
| | Web build and tests | No |
| | Contract lint and breaking-change check | No |
| | Terraform format, validate and policy scan | No |
| | End-to-end smoke on Docker Compose. It ends with a 20 s load at 32 clients, then the [invariant checker](adr/0017-testing-strategy-and-the-invariant-checker.md). From milestone 3, two instances of every Atlas service | From milestone 3, when a service first needs LocalStack |
| | Code scanning and dependency review | No |
| Merge to `main` | Build images and push them to the registry, tagged with the commit | No |
| Nightly | Full end-to-end suite. In a separate job: Terraform apply against LocalStack, Helm deploy of the [reference topology](#8-reference-topology-on-kubernetes) to kind, a smoke version of the drills. Short load test and [invariant checker](adr/0017-testing-strategy-and-the-invariant-checker.md) | Yes |
| Version tag | Images tagged with the version, SBOM, build provenance attestation, GitHub Release with notes | No |

- A drill is a scripted failure, such as losing a primary or cutting an instance off from the network. Its smoke
  version is a short run with little load. The full drills run on demand.
- There is one version number for the whole repository.
- GitHub Pages will publish the documents and the latest test, coverage and end-to-end reports.

### The one required check

- The only required check is a final job called `gate`. It always runs.
- Path filtering happens inside the workflow. `gate` passes only if every job that was needed passed.
- So a pull request that touches only documents is not left waiting for a check that never starts.

### Secrets on a public repository

- Jobs that need the LocalStack token are separate from jobs that do not.
- A pull request from a fork gets no secrets. Its token jobs are skipped and `gate` says so. A maintainer runs them
  after reading the change.
- A dependency update pull request reads the token from the separate secret store for dependency updates.
- A workflow never combines the `pull_request_target` trigger (which runs with the repository's secrets) with a
  checkout of the pull request's code.

### Database changes

Schema changes follow expand, migrate, contract, each in its own release:

- **Expand:** add the new shape beside the old one.
- **Migrate:** move data and code to the new shape.
- **Contract:** remove the old shape. It ships one release after the migrate step has been stable.

A service must run against the schema before and after each step.

Migrations run as a separate job, under the migrator role, before the service starts. A running service never holds the
migrator's credentials.

### Rollback

Rolling back means redeploying the previous image tag. Expand, migrate, contract makes this safe: the old image still
runs against the current schema. It is also ready there, because [readiness](#health-checks) asks for a schema at or
above the lowest version the image needs, not an equal one.

One limit: a build from before `reversed_entries` (V9) does not write that table. A later migration must run V9's backfill
again after that build is gone, and before a product flow can reach a reversal (milestone 4).

### Event schema changes

- Within a topic version, changes only add. The breaking-change check enforces this.
- Consumers ignore unknown fields.
- A breaking change is a new topic version, published beside the old one until consumers have moved.

## 5. Environments

There are two runtimes and one set of images.

| Environment | Runs on | Shape | Used for |
|---|---|---|---|
| `local` | Docker Compose | One instance of each service, one PostgreSQL server, one Kafka broker | The developer loop |
| `ci` | Docker Compose on a runner | As `local`, but two instances of every Atlas service from milestone 3 | Every pull request |
| `kind` | Kubernetes, four nodes on one runner | The *reference topology*, the fullest shape of Atlas: two instances of every service, replicated PostgreSQL, three Kafka brokers | Nightly, and on demand. Failover and rollout drills |

- In `kind`, Kubernetes manages the service containers: placement, restarts, health checks, rollouts, discovery and
  configuration.
- Compose stays because it starts in seconds and fits a laptop.
- Nothing is hosted permanently.

The development routes and the simulated bank:

- `/dev/v1` (routes that drive the simulator) exists only in `local` and `ci`, on the operator host.
- In `kind` it does not exist. The drill and load jobs call `bank-sim` inside the cluster.
- `bank-sim` keeps its state in an embedded file database (a database inside its own process) on its own volume.
- A restart keeps that state. It is never restored with Atlas.
- Deleting the volume is part of a full reset of the environment.

### Console users and the seed step

- Keycloak, the identity provider, imports its realm (users, clients and rules) from a file in `infra/` at start.
- The seed step creates the demo users, their passwords and their one-time-code secrets.
- It writes them to a git-ignored file. Nothing that can sign in is committed.
- The end-to-end tests compute the one-time codes from those secrets.
- Keycloak keeps its users, factors and sessions in its own database, `keycloak`: on the one PostgreSQL server
  locally, and on `pg-main` in `kind`. No Atlas service reads it. A restart of Keycloak loses nothing.
- The seed step gives each demo user a fixed subject, so the staff bindings in `edge` still match after a reset.

### What kind cannot show

- kind runs the nodes of a cluster as containers on one machine.
- It can show the mechanics, and the behaviour when an instance, a node or a primary is lost.
- It cannot show the loss of a machine, a zone or a region.
- Performance figures taken on it are pessimistic for CPU and optimistic for the network.

## 6. Compose profiles

| Profile | Starts |
|---|---|
| `core` | PostgreSQL, Kafka, LocalStack with its Terraform apply, the five services, `bank-sim`, Keycloak |
| `ui` | The console |
| `obs` | The telemetry stack |

LocalStack is in `core` because the services cannot run their journeys without it: `payments` needs KMS and Secrets
Manager, `recon` needs S3, SQS, KMS and Secrets Manager, `webhook-dispatcher` needs Secrets Manager, and `edge-api`
needs DynamoDB, KMS and Secrets Manager.

How `ci` runs two instances:

- It starts the same profiles as `local`, and asks Compose for two of each of the five Atlas services.
- `bank-sim`, Keycloak, PostgreSQL, Kafka and LocalStack stay single.
- A service that runs twice cannot claim a fixed host port. Callers reach it by its service name.
- Clients of internal gRPC calls balance across both instances.
- A small reverse proxy stands in front of the two `edge-api` instances, where the Ingress stands in `kind`. The tests
  and `bank-sim` call the proxy.
- The same proxy runs in `local`. It routes two host names, one for the marketplace API and console and one for the
  operator console, `/ops/v1` and `/dev/v1`, as the two Ingress hosts do in `kind` for all but `/dev/v1`.

Access on Compose:

- Grafana signs in through the identity provider and needs an operator role.
- Prometheus, Loki and Tempo are not exposed outside the Compose network.
- The identity provider's admin console is not exposed outside the Compose network either.

## 7. Memory budget

### On a laptop, with Compose

The budget is an 8 GB Docker limit. The estimates were made before any code. Keycloak's is measured in milestone 3a.

| Component | Estimate | Measured in milestone 1 (idle) |
|---|---|---|
| PostgreSQL | 300 MB | 49 MiB |
| Kafka | 800 MB | not built yet |
| `ledger` | 450 MB | 272 MiB |
| `payments` | 450 MB | built in part, not measured yet (limit 512 MB) |
| Four Go programs, about 50 MB each | 200 MB | `edge-api` 6 MiB; the other three not built yet |
| LocalStack | 700 MB | 574 MiB |
| Telemetry | about 1,000 MB | 406 MiB (Grafana 178, Tempo 111, Loki 51, Prometheus 35, Collector 31) |
| Keycloak | about 750 MB | not built yet |
| Console | about 50 MB | 2 MiB |
| **Total** | **about 4.7 GB** | **about 1.3 GiB for what exists** |

Measured on 2027-01-01 with `docker stats --no-stream`, a few minutes after `make up` with the `cloud` profile, on an
Intel Mac with Docker on Colima, with no requests beyond the health checks. Idle is not load.

- Every container gets a memory limit.
- The Java services cap their heap as a share of their container's limit.

### The reference topology, on a CI runner

A standard GitHub-hosted runner for a public repository has 4 virtual CPUs, 16 GB of memory and 14 GB of disk. The
memory figures below are estimates.

| Component | Estimate |
|---|---|
| PostgreSQL, six servers | 1.2 GB |
| Kafka, three brokers | 1.8 GB |
| `ledger` and `payments`, two instances each | 1.8 GB |
| Go programs | 0.5 GB |
| LocalStack | 0.7 GB |
| Keycloak | 0.75 GB |
| Telemetry | 1.0 GB |
| Operators (the programs that run PostgreSQL and Kafka) | 0.3 GB |
| Kubernetes itself | 1.5 GB |
| **Total** | **about 9.5 GB** |

- The rest of the memory is room for the extra instances of a rolling update and for the load generator.
- The 14 GB disk is the tighter limit. Image sizes are measured in milestone 5.

### The reference topology, on a laptop

- The full reference topology does not fit in an 8 GB limit.
- A small values file (Helm settings) runs one instance of each service, one server per PostgreSQL cluster and one
  broker.
- That shape has no standby and no copies. It shows the layout, not the redundancy.
- A kind cluster and the full Compose stack are not run at the same time on a laptop.

## 8. Reference topology on Kubernetes

The reason for this runtime is in [ADR-0020](adr/0020-kubernetes-as-the-reference-runtime.md). The rules for running
several instances are in [the architecture](03-architecture.md#7-running-as-a-distributed-system).

### Cluster and spread

- kind with one control-plane node and three worker nodes.
- One umbrella Helm chart in `infra/helm/atlas`, with a sub-chart per service.
- Instances of one service, the servers of one PostgreSQL cluster and the Kafka brokers are spread over different
  nodes. So draining one node (moving its work away) never takes two of them.
- For services this holds at two instances. With four `edge-api` instances on three workers, one node holds two.
- LocalStack, `bank-sim`, Keycloak, the Ingress controller (which receives outside traffic) and the metrics server
  (which feeds autoscaling) each run once.
- LocalStack, `bank-sim` and Keycloak are placed on one worker node that the drills never drain or kill. The node-drain
  drill and the instance-loss drills pick among the other nodes.

| Namespace | Holds |
|---|---|
| `atlas` | The Atlas workloads |
| `data` | PostgreSQL and Kafka |
| `observability` | The telemetry stack |
| The operators' own | CloudNativePG and Strimzi |

### Workloads

| Workload | Kind | Instances | Notes |
|---|---|---|---|
| `edge-api`, `payments`, `ledger`, `recon`, `webhook-dispatcher` | Deployment | 2 each | A disruption budget keeps one running. A rolling update adds one before it removes one |
| Console | Deployment, static files | 1 | |
| `bank-sim`, Keycloak, LocalStack | Deployment | 1 each | Outside Atlas's own code. Single on purpose. `bank-sim` has its own volume |
| Ingress controller, metrics server | Deployment | 1 each | Cluster add-ons. Single on purpose |
| PostgreSQL | Two CloudNativePG clusters | 3 each | [PostgreSQL](#postgresql) |
| Kafka | One Strimzi cluster | 3 | [Kafka](#kafka) |
| Migrations | One Job per service | | Runs under the migrator role before the rollout |
| Terraform apply | Job | | Creates the LocalStack resources |
| Telemetry | Deployments | 1 each | |

CloudNativePG is a Kubernetes operator for PostgreSQL. Strimzi is a Kubernetes operator for Kafka. Both are CNCF
incubating projects. An operator is a program in the cluster that creates and looks after other workloads.

### Health checks

| Check | Asks | On failure |
|---|---|---|
| Startup | Has the service finished starting? It gives a Java service time to start | The other two checks wait |
| Readiness | Can the instance serve? Its database is reachable, the schema version is at or above the lowest one its image needs, and it is not stopping | It gets no traffic |
| Liveness | Does the process answer? Nothing else | It is restarted |

- Liveness never checks a dependency, so a database outage does not restart every instance.
- Kafka being down does not make an instance unready, because requests do not need it.
- A newer schema does not make an instance unready. So old instances stay ready after the migration Job, and a rollback
  works.

### Stopping

1. A 5-second wait before the stop signal, so that traffic drains.
2. The instance fails its readiness check and takes no new work.
3. It finishes requests in flight and the message in hand, commits offsets, gives up its locks and closes its pools.
   This takes at most 25 seconds.

The grace period, after which Kubernetes kills the container, is 40 seconds.

A statement load is the exception to "finishes the message in hand":

- On a stop signal the load is abandoned and rolled back. The next receive of the queue message starts it again.
- The queue message is hidden from other receivers for 5 minutes, and the loader extends that while it loads.
- After five receives the message goes to the dead-letter queue.

### Rollout

- The migration Job runs first, with the expand step of [database changes](#database-changes).
- Then a rolling update replaces instances one at a time.
- Old and new versions run side by side while it lasts. This is why schema changes are expand, migrate, contract, and
  event schemas only add.
- Each Deployment sets a minimum ready time, 15 seconds (an estimate), before a new instance counts as available.
- gRPC clients resolve the headless name again when a connection closes. They wait at most 2 seconds to reconnect.
- How quickly a client sees a new address is unverified. Milestone 5 measures it and sets the minimum ready time above
  it.
- The target "no failed request during a rolling update" is counted at the edge, by a client that does not retry.
  Internal calls may use their one retry.

### Resources and configuration

- Every container has a memory request equal to its limit, and a CPU request.
- Each service has a ConfigMap.
- Database credentials come from the Secrets that the operator creates.
- Other secrets are read from Secrets Manager at run time, as on Compose.
- Each secret and key is meant for named services only ([who may read which](03-architecture.md#46-database-roles)).
  That limit is designed and reviewed, not demonstrated: LocalStack's free plan does not enforce it, so a compromised
  service could read another's secret.

### Network

- Ingress leads to `edge-api` and the console.
- The operator console and `/ops/v1` are served on their own host name, a second Ingress host. The marketplace host
  does not route `/ops/v1`.
- In a real deployment the operator host is reachable only from the company's network. `kind` shows the routing rule,
  not the network restriction.
- Internal Services are headless (they give a client the address of every instance). gRPC keeps one long connection,
  so clients balance round robin across those addresses.
- Server connections end after 5 minutes at most, so that new instances receive calls and load spreads.
- Grafana signs in through the identity provider and needs an operator role.
- Prometheus, Loki, Tempo and the identity provider's admin console are not exposed outside the cluster.
- Network policy is added in milestone 6.

### PostgreSQL

The decision is in [ADR-0019](adr/0019-postgresql-replication-failover-and-scaling.md).

| Cluster | Databases | Servers | Replication |
|---|---|---|---|
| `pg-ledger` | `ledger` | One primary, two standbys | Synchronous by quorum: method `any`, number 1, data durability `required` |
| `pg-main` | `payments`, `edge`, `recon`, `webhooks`, `keycloak` | One primary, two standbys | The same |

- Each service still has its own database and roles. No service reads another's.
- `keycloak` is the identity provider's database. No Atlas service reads it.
- The simulated bank's storage is on neither cluster. It is a [file database on its own volume](#5-environments).
- The ledger has its own cluster because its commit time is the system's write ceiling. It must not share disk with
  anything.
- A real deployment would give each service its own cluster. Two clusters are what the reference machine can hold.
- Three servers, not two. With two, losing the standby forces a choice between stopping writes and risking loss.
- `local` and `ci` have one server with the five service databases, the identity provider's own database, and no
  standby.

#### What synchronous replication gives and costs

The guarantee: **a commit that Atlas acknowledged is on two servers.** It survives the loss of any one server.

It holds on two conditions:

- One server is lost at a time.
- The commit's wait for the standby was not cut short.

What it does not cover:

- PostgreSQL writes a commit to the primary's disk before it waits for the standby. So a commit that was **not**
  acknowledged may or may not survive. Its outcome is unknown to the caller, who repeats with the same key.

The rules that keep it true:

- **Atlas never cuts a commit short.** No statement timeout applies to `COMMIT`: the session sets it to zero first. A
  request deadline does not cancel a commit in progress. A broken connection or a warning at `COMMIT` is an unknown
  outcome, never success and never refusal.
- **"Already done" is said only after the standby has it.** A repeat of `PostEntry` that finds its key in
  `entry_answers` first writes `entry_answers.confirmed_at` and commits. That commit waits for a standby, which by then
  holds everything before it. Only then does the ledger answer. Every service does the same before it answers a
  repeat from a command row or the command log. The outbox relay marks a batch as taken and commits before it
  publishes.
- **Work that leaves Atlas starts from a replicated row.** A bank send, an enquiry and a webhook attempt each take
  their row by writing a lease (a time-limited hold) and committing.

A primary cut off from its standbys cannot acknowledge a commit. Whether a wait that is cancelled returns success with
a warning is unverified. The three rules above do not depend on it. Milestone 5 tests it.

What it costs:

- A commit must wait even when no standby is there.
- Every commit waits for a network round trip and a second disk write.
- The hot-account ceiling is at most one divided by the commit time
  ([system design](04-system-design.md#the-hot-account)), so the ceiling drops.
- The hot-account benchmark is run again with a synchronous standby in milestone 5. Both figures will be written up.

#### Failover

```mermaid
sequenceDiagram
    participant S as "Service instances"
    participant RW as "Read-write Service"
    participant P as "Primary"
    participant B as "Standby"
    participant O as "CloudNativePG operator"

    S->>RW: write
    RW->>P: write
    Note over P: the primary is lost
    Note over S: transactions in flight fail
    O->>B: promote the standby that is furthest ahead
    O->>RW: follow the new primary
    S->>RW: retry with the same key
    RW->>B: write, one effect
    S->>RW: take leader locks again
    S->>RW: claim recovery finishes interrupted steps
```

- Services connect through the read-write Service, which follows the primary.
- An old primary that is cut off from both standbys cannot acknowledge a commit, because no standby confirms it. The
  [conditions](#what-synchronous-replication-gives-and-costs) above apply.
- Advisory locks (named locks held in the server's memory) and row locks are gone with the old primary. Leaders are
  chosen again and leased rows are retaken.
- A saga is a longer process made of local transactions. A claim is the mark a step puts on a record while it works.
  Claim recovery finishes the steps cut off between claim and save.
- The primary's pod is killed: writes resume within 60 seconds (the target). A drill will measure it.
- The primary's node is lost: milestone 5 measures and reports it. No target. Kubernetes must first notice the node,
  and how the operator handles a primary on an unreachable node is unverified.
- If two servers of a cluster are lost, the cluster stops accepting writes. It refuses rather than risk loss.
    - If the primary survives, it holds every commit Atlas acknowledged. Writes resume when a standby is back.
    - If the primary is one of the two, the survivor may lack commits that only the lost standby had confirmed.
      Promoting it could lose acknowledged commits. The rule is to bring a lost server back if its disk survives, and
      otherwise to [restore](#10-backups-and-restore). Whether the operator can be made to wait instead of promoting
      is a question for the milestone 5 drill.

#### Reads

- Each service has two connection pools: read-write to the primary, read-only to the standbys. Their sizes are under
  [connections](#connections).
- Only list and explorer queries use the read-only pool: lists of payments, payouts and sellers, the ledger explorer,
  statements and breaks, delivery history, the audit trail. They can be a few seconds behind.
- Everything that decides uses the primary: every command, every balance check, every idempotency lookup, and a read of
  one resource by id. So a caller can read back what it just wrote.
- The lag check: before it uses a standby connection, an instance asks that standby how old its last replayed commit
  is. Over 5 seconds, it uses the primary, through its existing read-write pool.
- On an idle system this overstates the lag. That only moves a few reads to the primary.

#### Connections

Every instance has bounded pools. Waiting for a connection is capped at 250 ms. The figures below are estimates. They
count one extra instance per service for a rolling update, and `edge-api` at its autoscaled maximum plus one.

| Connections to a primary | `pg-ledger` | `pg-main` |
|---|---|---|
| `ledger`: 3 instances, 10 each | 30 | |
| `payments`: 3 instances, 10 each | | 30 |
| `edge-api`: 5 instances, 4 each | | 20 |
| `recon`: 3 instances, 4 each | | 12 |
| `webhook-dispatcher`: 3 instances, 4 each | | 12 |
| Keycloak | | 20 |
| Leader lock sessions: two per `ledger` and `payments` instance, one per other instance | 6 | 17 |
| Migration job, invariant checker, operator and manual access | 10 | 10 |
| **Total** | **46** | **121** |
| Server limit to be set | 150 | 150 |

A *leader-only job* runs on one instance at a time. Every Atlas service has at least one, so each instance keeps a
session for its leader locks. A `ledger` instance and a `payments` instance keep two, one for the outbox relay and one
for the scheduled jobs (those of `payments` are not built yet): 6 on `pg-ledger`. The other services are counted at one
each, so `pg-main` has 6 + 5 + 3 + 3 = 17.

| Service | Leader-only jobs |
|---|---|
| `ledger` | Outbox relay, trial-balance check, creating journal partitions ahead of time, retention (deleting old rows), any balance snapshot |
| `payments` | Outbox relay, retention |
| `edge-api` | Finishing a `PENDING` marketplace, retention |
| `recon` | Outbox relay, missing-statement check, retention |
| `webhook-dispatcher` | Retention |

The read-only pools connect to the standbys, so they do not count against a primary. With one standby lost, the other
holds the whole row.

| Read-only pools, at the same instance counts | `pg-ledger` standbys | `pg-main` standbys |
|---|---|---|
| `ledger`: 3 instances, 4 each | 12 | |
| `payments`: 3 instances, 4 each | | 12 |
| `edge-api`: 5 instances, 2 each | | 10 |
| `recon`: 3 instances, 2 each | | 6 |
| `webhook-dispatcher`: 3 instances, 2 each | | 6 |
| **Total** | **12** | **34** |

- With one server, in `local` and `ci`, both pools reach it. Its limit is set to hold both, and Keycloak's.
- There is no connection pooler in version 1. PgBouncer in transaction mode does not support the session-level advisory
  locks that the leaders use. If a pooler is added later, request traffic goes through it and leaders keep direct
  connections.

#### Timeouts that bound a silent failure

A silent failure is one where the other end vanishes without closing the connection. These are design values that
milestone 5 tunes.

| Where | Setting | Value |
|---|---|---|
| PostgreSQL, service roles | Idle in a transaction | 10 s, then the session is ended and its locks are freed |
| PostgreSQL, service roles | Waiting for a lock | 2 s |
| PostgreSQL, request paths | One statement | 5 s. None for the statement load and for migrations, which set their own. Never on `COMMIT` |
| PostgreSQL, server side | TCP keepalive | idle 5 s, interval 2 s, 3 probes; unacknowledged data 10 s |
| Clients | Connect | 2 s |
| Clients | Socket read | 10 s |
| Connection pools | Lifetime, checks | 5 minutes at most; checked before use after 5 s idle; a connection that reports "read-only transaction" or any connection error is dropped |
| Migrations | Waiting for a lock | 5 s, then the Job retries |

- With these, a lock or a leader lock held by an instance that vanished is freed in about 15 seconds (an estimate).
- A connection that breaks while a `COMMIT` waits is an [unknown outcome](#what-synchronous-replication-gives-and-costs).
- A drill cuts an instance off from the network in the middle of a posting.

#### Growth and retention

The journal only grows, so it is partitioned by month. Short-lived rows are removed by a scheduled job. The partitions,
the tables that keep keys unique and the retention periods are in the
[data model](04-system-design.md#6-data-model).

#### Beyond one primary

Not built. The path is to split the ledger by marketplace into several ledgers, each with its own share of the platform
accounts, so that no entry crosses a split. Promise I4 would then be a sum across them. Version 1 only makes sure that
no entry spans two marketplaces, which keeps that path open.

### Kafka

- Three brokers run by Strimzi, in KRaft mode (Kafka's own controllers, with no separate coordinator).
- Each node is both controller and broker. Strimzi recommends separate ones for real use.
- Topics have three copies and need two in sync.
- Producers wait for all in-sync copies and are idempotent.
- So an acknowledged publish survives the loss of one broker, and publishing goes on with one broker down.
- With two down, publishing stops and outbox rows wait. The outbox is the table of events not yet published.
- Six partitions per topic. The count is fixed at creation, because changing it would map keys to other partitions.
- One consumer group per service. Its partitions are shared among the instances.
- `local` and `ci` have one broker and one copy.

### Autoscaling

- `edge-api` runs between 2 and 4 instances, scaled on CPU.
- A CPU-based HorizontalPodAutoscaler needs metrics-server.
- The load is synthetic, so this is here to show the mechanism. It is on the [cut line](01-scope.md#cut-line).

### What this cannot show

- The limits of kind are in [section 5](#what-kind-cannot-show). All four nodes share one machine and one disk.
- `bank-sim`, Keycloak, LocalStack, the Ingress controller and the metrics server run once. Losing one is not a
  redundancy test.
- LocalStack stands in for services that a cloud provider keeps redundant itself. It keeps no state across a restart.
  Losing it in `kind` is a [reset](#a-localstack-restart), not a failover.

## 9. Failure behaviour

| Dependency down | What each service does |
|---|---|
| Kafka | Requests still succeed: state and outbox row are in the database. Outbox rows wait, and outbox age alerts. Webhooks, the reconciliation feed and the attention queue are late. No money step waits for Kafka. |
| A service's database | That service answers 503. Its consumers stop without committing offsets and retry with backoff. Other services carry on. |
| The identity provider | Nobody can sign in to the console, so no step-up either. Tokens already issued work until they expire (5 minutes). The signed API, bank calls and all background work are not affected. An `edge-api` instance that starts meanwhile has no public keys to check tokens with: it serves signed traffic and answers console requests with 503 `IDENTITY_PROVIDER_UNAVAILABLE` until it can fetch them. |
| The bank | Pay-ins are not affected. Payouts and refunds stay `RESERVED` or become `UNKNOWN`. The sender and the enquiry back off. |
| LocalStack: KMS or Secrets Manager | `payments` cannot encrypt or decrypt, so destination changes and sends fail closed and are retried. A new credit notification is not stored and not acknowledged, and the bank sends it again. `edge-api` serves from its 60-second cache, then refuses signed requests. Deliveries wait. |
| LocalStack: DynamoDB (the key-value store) | `edge-api` refuses mutating requests from marketplaces and consoles with 503, because it cannot record the idempotency key. Bank calls still pass: bank facts are protected by the bank reference. Reads pass, and are not rate limited meanwhile. |
| LocalStack: S3 or SQS | Statement loading waits. The queue delivers again. |
| One instance of a service | Kubernetes restarts it. The other instance serves. Its Kafka partitions move to the other instance. Its leased rows are retaken when the lease ends. A leader lock is free when its session ends: at once if the connection closes, within about 15 seconds (an estimate) if the instance vanishes. Requests in flight on it fail and are retried with their key. |
| The primary's pod is killed | A standby is promoted. Until then that cluster's services answer 503. Target: writes resume within 60 seconds. A commit that Atlas acknowledged is kept, on the [stated conditions](#what-synchronous-replication-gives-and-costs). Leaders are chosen again. Claim recovery finishes interrupted saga steps. |
| The primary's node is lost | The same steps, once Kubernetes has noticed the node. The time is measured in milestone 5. No target. |
| One standby | Commits go on with the other standby. An alert fires. |
| Two servers of one cluster | Writes stop. If the primary is one of them, [restore](#10-backups-and-restore). If it survives, writes resume when a standby is back. |
| One Kafka broker | Publishing and consuming go on. Partition leaders move. An alert fires. |
| Two Kafka brokers | Publishing stops. Requests still succeed and outbox rows wait. |
| A node is drained | The spread and the disruption budgets keep one instance of every service. A primary on the node is switched over first. The drill never drains the node that holds the [single pieces](#cluster-and-spread). |
| A rolling update | Old and new instances run together. Target: no request fails, counted at the edge by a client that does not retry. |
| An instance is cut off mid-posting | It becomes unready. The server ends its session and frees its locks within about 15 seconds (an estimate). Until then, work that needs the same lock gives up after 2 seconds. The cut-off request has an unknown outcome until it is repeated with its key or claim recovery finishes it. |
| LocalStack is lost in `kind` | Secrets created at run time, queued messages, statement files and the database backups with their write-ahead-log archive are gone. The run is reset: the documented wipe and seed. |

- The rows for KMS, the key-value store and S3 are exercised by blocking the connection, not by stopping LocalStack,
  which would destroy its state.

The rows about instances, nodes and rolling updates describe `kind`. On Compose with one instance, a lost instance is
an outage of that service until it restarts.

### A LocalStack restart

LocalStack keeps state only while its container lives. Keeping state across restarts is not part of the free plan
(LocalStack licensing page, read 2026-12-31). Three rules follow.

- In `local`, `ci` and `kind`, Terraform creates the KMS keys with a fixed key id and fixed key material, using
  LocalStack's `_custom_id_` and `_custom_key_material_` tags. Applying Terraform again after a restart then gives the
  same keys, and the encrypted values in the databases stay readable. These tags exist only in LocalStack. The
  milestone 1 spike (a short experiment) is to confirm this in practice.
- Secrets created while running (webhook signing secrets) and queued messages are still lost on a restart. So locally
  the stack starts and stops together. The way back from a LocalStack restart is a documented reset that wipes the
  databases, LocalStack and the `bank-sim` volume together and seeds again.
- The same rule holds in `kind`. The fixed keys do not remove it: a reset of LocalStack always resets the databases
  and the `bank-sim` volume with it.

### Poison messages and dead letters

A dead letter is a message set aside because it cannot be processed. Errors are sorted into two kinds.

| Kind | Examples | What the consumer does |
|---|---|---|
| Dependency error | Database down, timeout, deadlock | Retries for ever with backoff and pauses meanwhile. Lag alerts. |
| Permanent error | Cannot be decoded, breaks the contract | Tries five times, then sends it to the dead-letter topic. |

- Unknown event types are skipped by design.
- Any dead letter alerts at once.
- Dead-letter topics keep messages 30 days.
- After the cause is fixed, a documented *redrive* command publishes the dead letters to their topic again.
- SQS follows the same shape: a redrive policy with five receives, a dead-letter queue, the same alert and the same
  redrive step.

## 10. Backups and restore

- A backup is a base backup plus the archived write-ahead log (PostgreSQL's record of every change), kept in object
  storage. A database can then be restored to the last archived moment.
- In `kind`, each of the two clusters has its own backup. CloudNativePG writes it through its Barman Cloud plugin.
- **Not yet confirmed:** that the plugin accepts LocalStack's S3 endpoint. The milestone 5 spike (a short experiment)
  checks it.
- Locally, one PostgreSQL server holds every database, so a restore brings them back to the same instant.
- The object storage is LocalStack's, so the backups and the archive last only as long as that container. A restore
  drill keeps LocalStack running.
- In a real deployment the object storage is durable and separate from the cluster.
- While the archive cannot be reached, write-ahead log builds up on the primary's disk. Archive lag has a
  [metric and an alert](#metrics).
- A cluster that has lost two servers, one of them the primary, is brought back this way.

### What a restore loses, and the order of work

Restore is the last resort. Synchronous replication covers the loss of one server, on the
[stated conditions](#what-synchronous-replication-gives-and-costs). A restore covers the loss of a whole cluster, and
it loses the commits acknowledged after the last archived write-ahead log. Keeping archive lag short keeps that window
short.

The restore target of 15 minutes ([targets](01-scope.md#targets)) is the time to restore the ledger database only. The
whole procedure below takes longer.

Some things do not go back in time with the databases:

- **Kafka.** It still holds events from after the restore moment, about work the databases no longer know.
- **The key-value store.** It still holds idempotency records for requests the databases no longer know. A retry
  would be answered "done" for a payout that does not exist.
- **The world outside.** The bank has moved money, and marketplaces have received webhooks.
- **Statement files.** Files already loaded stay in the bucket, and their queue messages are gone.

Access changes are the opposite case: they do go back. The identity provider's database is on `pg-main`.

So the order is:

1. Stop the services and the identity provider.
2. Restore both clusters to the same moment, the latest that both archives hold. The services' records refer to each
   other, so one cluster is never restored alone. Locally there is one server, so this is one restore.
3. Recreate the topics empty. Reset every consumer group to the start of its topics, and clear `recon`'s stored "end of
   topic" positions.
4. Delete **all** edge idempotency records, not only those after the restore moment. The command rows in the databases
   cover repeats.
5. Mark as unpublished the outbox rows of the last 7 days (all that are kept). The relays publish them again, and each
   inbox (the record of messages already handled) drops what its service had handled.
6. Start the identity provider and the services, with marketplace and bank traffic still closed. Claim recovery
   finishes the saga steps (the local transactions of a longer process) that were cut off, under their original keys.
7. Review the access changes made in the lost window, and redo them. They are read from the logs, which are outside the
   databases:
   - revoked API keys;
   - rotated webhook secrets;
   - staff bindings;
   - suspensions;
   - the identity provider's users and second factors.
8. Run the [invariant checker](adr/0017-testing-strategy-and-the-invariant-checker.md), with its cross-service check.
   "The same moment" for two clusters rests on two clocks. So the check lists every `payments` state without its ledger
   entry, and every entry without its state.
9. Open traffic. Tell marketplaces which window was lost, and ask them to repeat its commands first.
10. Then announce again the statement files that were loaded after the restore moment: a script lists the bucket and
    sends the queue messages. Reconcile them.

Why marketplaces repeat before the statements are matched:

- A payout id and a refund id are made from the command's scope and idempotency key, in separate namespaces. So a payout
  or refund asked for again with the same key is the same instruction to the bank, and the bank does not pay twice.
- Repeated **before** the statement for that day is reconciled, it settles normally.
- If the statement is reconciled first, the forgotten debit is an unmatched debit and the shortfall stays.
- A real bank remembers an idempotency key for a limited time. That limit is outside the simulator.

What the lost window leaves behind:

- A bank movement Atlas has forgotten appears on a statement as `MISSING_IN_LEDGER`. A forgotten pay-in is ingested
  normally.
- A forgotten payout or refund that is not repeated in time becomes an unmatched debit: a shortfall.
- Telling marketplaces which window was lost is done by hand.
- Version 1 finds these differences. It does not repair them.

The tool for steps 3 to 6 and step 10 is part of the milestone 5 drill.

### What shows that a commit was lost

- The invariant checker cannot see a lost commit. It removes the entry, its postings and its answer together.
- So the load generator writes every command it saw acknowledged, with the returned ids, to a file outside the
  databases.
- After each failover drill a check confirms that each still exists and has its entries.
- The checker's cross-service check covers the other gap: every `payments` state that implies a ledger entry has it,
  and the reverse.
