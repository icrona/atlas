# ledger

The only service that records money. It answers six gRPC methods of `atlas.ledger.v1.LedgerService`
([the contract](../../contracts/proto/atlas/ledger/v1/ledger.proto)):

| Method | Does |
|---|---|
| `OpenAccount` | Opens an account of a marketplace in SGD, once for each key. A repeat with another body answers `ALREADY_EXISTS`. The platform's accounts come from migrations only. |
| `PostEntry` | Posts one journal entry, the only way a balance changes ([how](../../docs/04-system-design.md#3-how-an-entry-is-posted)). |
| `GetBalance` | One account and its balance. |
| `ListEntries` | Entries in id order, 50 to a page unless asked, at most 200. With an account filter, paging on from the last id misses nothing, also when the database's clock steps back. Without it, the listing is best effort. |
| `ListAccounts` | Accounts with their balances in id order, filtered by owner and type, 50 to a page unless asked, at most 200. One page is one snapshot. |
| `TrialBalance` | All balances added up by normal side, and the difference. |

Failures carry a detail code in a `google.rpc.ErrorInfo`
([the table](../../docs/handover/M2.md#grpc)). Two more cases:

- A reversed entry that is not in the journal answers `NOT_FOUND`.
- A month with no partition, and a database that cannot be reached, answer `UNAVAILABLE`.
- No database connection within 250 ms answers `RESOURCE_EXHAUSTED`, which callers do not retry.
- A call whose deadline has passed answers `DEADLINE_EXCEEDED` and does nothing.
- A call above the cap on calls in flight answers `RESOURCE_EXHAUSTED` with `OVERLOADED`, before anything is done for
  it ([limits](#limits-on-connections-and-calls)).

The first migration creates the `accounts` table and three platform accounts. Later ones create the journal, the stored
answers, the bank movements and the outbox, with their privileges. Posting writes one outbox row for each entry, and
the [outbox relay](#outbox-relay) publishes it.

### Not built yet

- **A production key for `payments`** (milestone 3a). Only the development key exists.
- **Alerts and dashboards** (milestone 5), and a deadlock counter
  ([why](../../docs/postmortems/2027-01-02-reversed-lock-order.md)).

## Who may call

Every gRPC call needs an internal token in the `authorization` metadata, as `Bearer` (health checks and the operations
port do not). It is checked before the method runs, so a refused call never reaches the database.

- A JWT signed with EdDSA (Ed25519). Nimbus JOSE+JWT reads it. The JDK checks the signature.
- The public key is picked by `iss`, from the configured callers. The header picks nothing, and any other algorithm is
  refused.
- `aud` is `ledger`. `iat` and `exp` are required, at most 60 seconds apart, with 5 seconds of leeway
  ([the design](../../docs/03-architecture.md#72-rules-for-more-than-one-instance)). Times are whole seconds.
- The token is three parts of unpadded base64url, each written the canonical way.
- `sub` and `role` are required. So is exactly one of `marketplace_id` and `scope: "platform"`.
- Refused: `UNAUTHENTICATED` with `INVALID_TOKEN` for a bad token, `PERMISSION_DENIED` with `FORBIDDEN` for a caller
  that may not.

Roles: `payments` carries `service` or a user's role (the five console roles, `marketplace_api`). `recon` carries
`service`. `edge-api` carries a user's role.

| Caller | Methods | Scope |
|---|---|---|
| `payments` | `PostEntry`, `OpenAccount` | A marketplace, or `platform` |
| `edge-api` | `GetBalance`, `ListAccounts`, `ListEntries` | A marketplace (any role of the design), or `platform` (an `ops_` role) |
| `edge-api` | `TrialBalance` | `platform` (an `ops_` role) |
| `recon` | `GetBalance` of `SUSPENSE`, `ListEntries` of `BANK_SAFEGUARDING` | `platform` |

- A marketplace token of `payments` posts entries of its marketplace only. An entry that names none needs `platform`.
- A marketplace token reads under the tenant role, so another marketplace's account answers `NOT_FOUND`.
- The public keys come from the environment in this milestone. In production they would be read from Secrets Manager.
  That is not built.
- The key pairs in [`infra/compose/dev.env`](../../infra/compose/dev.env) are public development values. The one of
  `payments` is trusted in the `local` and `ci` profiles only.
- Outside `local` and `ci` the start fails on any committed development key. In every profile it fails when two callers
  share one key.
- In tests, [`TestTokens`](src/test/java/dev/atlas/ledger/integration/TestTokens.java) mints tokens:
  `TestTokens.from("payments").marketplace(shop).sign()`, or `asTheRightCaller()` on a stub.

## Limits on connections and calls

- A connection is ended after 5 minutes (`LEDGER_GRPC_MAX_CONNECTION_AGE`), so that clients spread over the instances
  again. gRPC shifts the age by up to a tenth. Calls in flight finish first, within 30 seconds, and no call fails.
- At most 100 calls are in flight at once (`LEDGER_GRPC_MAX_CALLS_IN_FLIGHT`). The cap stands before the token check.
  Health checks are not counted.
- A call that is let in waits at most 250 ms for a database connection.

## Outbox relay

Publishes each `EntryPosted` row to `ledger.entries.v1`, keyed by the entry id
([the shared relay and its rules](../../libs/java/README.md#the-outbox-relay)).

- **Off unless `LEDGER_KAFKA_BOOTSTRAP_SERVERS` is set.** Without it the rows wait.
- The topic must exist: the ledger does not create it.
- It is job number 3 of the leader locks. Its session is its own, named `ledger:outbox-relay:<host name>` in
  `application_name`.
- It reads and marks on the pool of `ledger_platform`, in transactions of their own. It holds no connection while it
  sends.
- Kafka being down does not stop posting, and does not change readiness.

| Metric | Labels | Meaning |
|---|---|---|
| `atlas_outbox_oldest_unpublished_age_seconds` | | Age of the oldest row taken to be published; 0 with none, no value before the first read. The leader only. |
| `atlas_leader_lock_changes_total` | `job` = `outbox-relay` | Times this instance took or lost the lead |

## How an entry is posted

- One transaction of the platform unit of work. Locks are taken in one order: the key (an advisory lock), the accounts in
  ascending id order, then the bank reference.
- The accounts are locked until the commit, so little happens in between. The posting makes four round trips to the
  database after the statement that locks them: the bank reference's row (with its savepoint), one statement that writes
  everything, and the two that end the transaction (`SET LOCAL statement_timeout = 0`, then `COMMIT`).
- The one statement is made of data-modifying common table expressions: balances, entry, postings, bank net, answer,
  event. Their order is the order of its table locks, which making a month relies on
  ([why](#making-a-month-while-posting)). [The measurements](../../docs/deep-dives/hot-accounts.md).
- An entry has two to 100 postings. One statement writes it under the account locks, and a statement has 5 seconds.
- A stored answer is returned after `confirmed_at` is written and committed.
- Too little money is stored as the key's answer. No other refusal is stored, and none leaves a row behind.
- Entry, account, posting and event ids are UUID version 7, made from the database's clock. An entry's is made from a
  reading taken once its accounts are locked, by the statement that locks them.
- An entry's id is also above `last_entry_id` of each of its accounts. After the clock steps back, the time in an id can
  be ahead of `created_at`.
- A reversal points at a recording with the same bank reference and, unless that has none, the same marketplace.
- An entry is reversed at most once. The check reads `reversed_entries` under the lock on the bank reference's row. That
  table is not partitioned, so its primary key refuses a second reversal too.

## Scheduled jobs

| Job | Does | Runs |
|---|---|---|
| Trial balance | Computes the [trial balance](../../docs/02-domain-model.md) and records the difference. A difference that is not zero is logged at `ERROR`. Nothing is repaired. | Every 60 seconds |
| Journal partitions | Makes the partitions of the current month and the next two, where they are missing, through `ledger.create_month_partitions` | Every hour |

Both run on the leader only ([architecture, section 7.2](../../docs/03-architecture.md#72-rules-for-more-than-one-instance)).

- Each instance keeps one database session of `ledger_platform`, outside the pools, for the locks of these jobs. The
  relay has another.
- Each job has a session-level advisory lock. Its key is the pair `(0x41544C53, n)`: 1 for the trial balance, 2 for the
  partitions, 3 for the relay. A pair cannot collide with the single keys that posting uses.
- An instance that does not lead asks again every 5 seconds. One that takes the lead runs the job at once.
- A stop, or the end of the session, frees the locks.
- The jobs' work uses the pool of `ledger_platform`. A run that gets no connection in time (250 ms by default) is left out and
  counted.
- A run that fails is logged at `ERROR`. One that failed or was left out runs again after 5 seconds, and the wait
  doubles up to 1 minute. It is never longer than the job's interval.
- Readiness does not depend on the jobs or on the partitions.

### Making a month while posting

- A new partition gets its parent's foreign keys. That takes `SHARE ROW EXCLUSIVE` on `accounts`, `journal_entries`,
  `postings` and the journal's partitions: writers wait, readers do not.
- `ledger.create_month_partitions` takes the three table locks first, in the order posting writes them
  ([V5](src/main/resources/db/migration/V5__partition_creation_locks_in_posting_order.sql)). So it cannot deadlock
  with a posting.
- The job waits at most 100 ms for each lock, then gives way to posting and tries again later.
- A month that is there takes no table lock.
- Measured with 8 clients posting, on a laptop running PostgreSQL in a virtual machine: the transaction that makes one
  month, with its lock wait and commit, took 105 ms at the median and 167 ms at most over 80 months. Writers wait for
  no longer than that. The job makes one month in each calendar month.
- With the order of V2 the same test had 181 deadlocks.

### Metrics

Exported by the OpenTelemetry Java agent, so only when `OTEL_EXPORTER_OTLP_ENDPOINT` is set. The names are as in
Prometheus.

| Metric | Labels | Meaning |
|---|---|---|
| `atlas_trial_balance_difference_minor` | `currency` | Total debits minus total credits. The leader only. |
| `atlas_trial_balance_last_success_timestamp_seconds` | | When this instance last computed it. It stays after the lead is lost, so take the `max`. |
| `atlas_journal_partition_months_ahead` | | Months after the current one that have partitions. -1: the current month has none. The leader only. |
| `atlas_leader_lock_changes_total` | `job` | Times this instance took or lost a lead |
| `atlas_scheduled_job_skipped_runs_total` | `job` | Runs left out for lack of a connection |
| `atlas_scheduled_job_failures_total` | `job` | Runs that failed |

### Alerts

No rules are wired: dashboards and alerts are milestone 5. The rules the
[operations view](../../docs/05-operations-view.md#3-service-level-objectives) asks for are:

| Alert | Expression |
|---|---|
| The books do not balance | `atlas_trial_balance_difference_minor != 0` |
| No trial balance for 5 minutes | `time() - max(atlas_trial_balance_last_success_timestamp_seconds) > 300 or absent(atlas_trial_balance_last_success_timestamp_seconds)` |
| The next month's partition is missing | `min(atlas_journal_partition_months_ahead) < 1` |

## Layout

| Package under `dev.atlas.ledger` | Holds |
|---|---|
| `domain` | Accounts, journal entries, money, and the decision what to do with a request to post |
| `application` | The use cases: open an account, post, the three queries, the partitions, leadership and readiness |
| `application.port.out` | What the use cases need from outside: the units of work, the stores, the partitions, the leader locks, the trace context and the schema version |
| `adapter.in.grpc`, `adapter.in.ops` | The gRPC methods, and the health endpoints |
| `adapter.in.scheduler` | The scheduled jobs and their metrics |
| `adapter.out.postgres` | PostgreSQL through jOOQ, and the Flyway migration step |
| `adapter.out.telemetry` | The current span, through the OpenTelemetry API |
| `adapter.out.kafka` | Where the events go, and each one's key and name |
| `adapter.contract` | An entry as the contracts write it, for answers and events |
| `config` | Wiring and the entry point |

- ArchUnit tests fail the build when a dependency points the wrong way.
- The gRPC server is the one from Spring Boot (`spring-boot-starter-grpc-server`).
- Java code for the protobuf files and for the tables is generated by the build and is not committed. jOOQ reads the
  migration files, so the build needs no database.

## Build and test

Run these from the repository root. You need JDK 25. The tests also need Docker.

| Command | Does |
|---|---|
| `make test-java` | Unit, architecture and integration tests |
| `make lint-java` | Formatting and architecture rules. No Docker needed. |
| `make mutation` | Mutation tests the domain, and the token rules of `libs/java`, with PIT. No Docker needed. Fails under 85 % killed. |
| `./gradlew build` | The tests and the formatting check, and the jar |
| `./gradlew spotlessApply` | Formats the code |

The integration tests start their own PostgreSQL and Kafka with Testcontainers. If your Docker is not at
`/var/run/docker.sock`, as with Colima, say where it is:

```sh
export DOCKER_HOST="unix://$HOME/.colima/default/docker.sock"
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
```

## Mutation testing

[PIT](https://pitest.org) changes the domain's compiled code in small ways, one at a time. Each changed copy is a
*mutant*. A test that fails *kills* it. A mutant that lives points at a rule that no test checks.

```sh
make mutation
```

- It mutates `dev.atlas.ledger.domain` and runs that package's tests only. It needs JDK 25, not Docker.
- It fails when less than 85 % of the mutants are killed ([the brief](../../docs/handover/M2.md#tests)). The threshold
  is `mutationThreshold` in [`build.gradle.kts`](build.gradle.kts).
- Measured on an Intel laptop with other work running: 40 to 75 seconds, with the dependencies downloaded.
- Measured score: 99.5 %. 241 of 242 mutants are killed.

### Reading the result

- The last lines give the score and each mutant that was not killed, with its file and line.
- `build/reports/pitest/index.html` shows them in the source. `mutations.xml` beside it lists every mutant.
- `SURVIVED`: tests ran the line and passed. Add a test that tells the two behaviours apart.
- `NO_COVERAGE`: no domain test runs the line. Tests outside the domain package do not count here.

### Equivalent mutants

An *equivalent* mutant behaves like the original, so no test can kill it. Leave it, and write it down here. Do not
change the code or lower the threshold to hide it.

| Mutant | Why it is equivalent |
|---|---|
| `JournalEntry.checkBalance`, `posting.side() == Side.DEBIT` negated | Debits are added up as credits, and credits as debits. The totals are only compared for equality, and both overflow with the same refusal. Nothing else reads them. |

### In CI

The [`mutation` workflow](../../.github/workflows/mutation.yml) runs `make mutation`:

- every night, and on demand (`workflow_dispatch`);
- on a pull request that changes the domain's main code or the PIT setup.

It is not part of `gate`, so it does not block a merge. It puts the score in the job summary and keeps the report as
the artifact `pit-report` for 14 days.

- The nightly run and the on-demand button work only once the workflow is on the default branch.
- GitHub turns off scheduled workflows in a public repository after 60 days with no activity. Turn it on again in the
  Actions tab.

## Image

```sh
docker build -f services/ledger/Dockerfile -t atlas/ledger .
```

It runs as a non-root user. The heap is 60% of the container's memory limit.

The image holds the OpenTelemetry Java agent, pinned by version and checksum in the [`Dockerfile`](Dockerfile). [`entrypoint.sh`](entrypoint.sh) attaches it
to the serving JVM only, and only when `OTEL_EXPORTER_OTLP_ENDPOINT` is set. `migrate` and `healthcheck` never have it.

## Database

Four roles ([architecture, section 4.6](../../docs/03-architecture.md#46-database-roles)).

| Role | Used by | May |
|---|---|---|
| `ledger_migrator` | The migration step only | Owns the `ledger` database and schema |
| `ledger_tenant` | The service, for work of one marketplace | Read accounts and journal rows of that marketplace. No writes. |
| `ledger_platform` | The service, for all other work | Read and insert. Update only balances, bank nets, `confirmed_at`, and `taken_at` and `published_at` of the outbox. Create partitions. |
| `ledger_checker` | The invariant checker | Read |

- No runtime role can update or delete a journal row, or change the schema.
- The service has one connection pool for `ledger_tenant` and one for `ledger_platform`, and one connection of
  `ledger_platform` for readiness, one for the leader locks of the jobs (`ledger:trial-balance,journal-partitions:<host name>`) and, with Kafka, one for
  the relay's.
- Every connection is read committed, which the locking relies on.
- [`db/init-roles.sh`](db/init-roles.sh) creates the database and the four roles. A PostgreSQL superuser runs it once.
  It fits in `/docker-entrypoint-initdb.d` of the official image, and reads `LEDGER_DB_MIGRATOR_PASSWORD`,
  `LEDGER_DB_PASSWORD`, `LEDGER_DB_TENANT_PASSWORD` and `LEDGER_DB_CHECKER_PASSWORD`.
- The image runs that script only on an empty volume. A volume from milestone 1 has no tenant or checker role, and the
  migration fails on it. `make down` removes the volume.

### Row-level security

- `accounts`, `journal_entries` and `postings` have `FORCE ROW LEVEL SECURITY`.
- `ledger_tenant` sees rows of the marketplace in `atlas.marketplace_id`, which each transaction sets for itself.
  Without it, it sees no row.
- It never sees a row without a marketplace, so no platform account and no balance of `BANK_SAFEGUARDING`.
- A posting repeats its entry's `marketplace_id`, so the policy needs no join.
- `ledger_migrator` has no policy, so it sees no row. A migration that changes rows turns `FORCE` off and on again.

### Partitions

- `journal_entries` and `postings` are partitioned by month (UTC) on the entry id.
- A UUID version 7 starts with its time in milliseconds, and PostgreSQL compares UUIDs byte by byte. A month is the
  range from the smallest UUID of its first millisecond to that of the next month.
- The migration creates the current month and the next two with `ledger.create_month_partitions`. The function skips a
  month that is there. The [partition job](#scheduled-jobs) calls it.
- An entry for a month with no partition is refused and writes nothing.

- The migration step is the same program with the argument `migrate`. It applies the migrations and exits:
  `docker run ... atlas/ledger migrate`.
- The service does not migrate when it starts.
- The same program with the argument `healthcheck` calls `/readyz` of the instance in the same container and exits 0
  or 1. The image has no curl or wget.

## Environment variables

| Name | Needed by | Meaning |
|---|---|---|
| `ATLAS_PROFILE` | Service | `local`, `ci` or `kind` |
| `LEDGER_EDGE_API_PUBLIC_KEY` | Service | Ed25519 public key of `edge-api`, base64 of the DER form |
| `LEDGER_PAYMENTS_DEV_PUBLIC_KEY` | Service, optional | The development key of `payments`. Ignored outside `local` and `ci` |
| `LEDGER_RECON_PUBLIC_KEY` | Service, optional | Public key of `recon` |
| `LEDGER_DB_URL` | Both | JDBC URL, for example `jdbc:postgresql://localhost:5432/ledger` |
| `LEDGER_DB_USER` | Service | `ledger_platform` |
| `LEDGER_DB_PASSWORD` | Service | Its password |
| `LEDGER_DB_TENANT_USER` | Service | `ledger_tenant` |
| `LEDGER_DB_TENANT_PASSWORD` | Service | Its password |
| `LEDGER_DB_MIGRATOR_USER` | Migration step | `ledger_migrator` |
| `LEDGER_DB_MIGRATOR_PASSWORD` | Migration step | Its password |
| `LEDGER_DB_POOL_SIZE` | Service, optional | Connections of `ledger_platform`. Default 7 |
| `LEDGER_DB_CONNECTION_WAIT_MS` | Service, optional | How long a call waits for a connection before it is turned away. Default 250 |
| `LEDGER_DB_TENANT_POOL_SIZE` | Service, optional | Connections of `ledger_tenant`. Default 2 |
| `LEDGER_GRPC_PORT` | Service, optional | Default 9090 |
| `LEDGER_OPS_PORT` | Service, optional | Default 8081 |
| `LEDGER_TRIAL_BALANCE_INTERVAL` | Service, optional | How often the trial balance runs. Default `60s` |
| `LEDGER_PARTITION_INTERVAL` | Service, optional | How often the partitions are checked. Default `1h` |
| `LEDGER_LEADER_RETRY_INTERVAL` | Service, optional | How often an instance asks for a lead. Default `5s` |
| `LEDGER_KAFKA_BOOTSTRAP_SERVERS` | Service, optional | Kafka's address, for example `kafka:9092`. Empty: the relay is off |
| `LEDGER_GRPC_MAX_CONNECTION_AGE` | Service, optional | How long a connection lasts. Default `5m` |
| `LEDGER_GRPC_MAX_CALLS_IN_FLIGHT` | Service, optional | Calls in flight at once. Default 100 |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | Service in the image, optional | Where traces, metrics and logs go (OTLP over HTTP). Empty: no agent, nothing exported |

With the endpoint set, the agent reads OpenTelemetry's other variables too, such as `OTEL_SERVICE_NAME` (`ledger` in
Compose). It records the gRPC call, the SQL query, the connection pool and the JVM.

A missing required value stops the start and names the variable.

## Ports, health and stopping

- 9090: gRPC, without TLS.
- 8081: operations.
  - `GET /livez` answers 200 while the process answers. It checks nothing else.
  - `GET /readyz` answers 200 when the database is reachable, the schema is new enough and the service is not
    stopping. Otherwise 503.
- On SIGTERM, `/readyz` fails first. Calls in flight have 25 seconds to finish. Then the connection pools close.
- Logs are JSON on standard output. With the agent, a line written during a call has `trace_id` and `span_id`, and
  logs also go over OTLP.
