# payments

The service that runs the money path: marketplaces' fee rules, sellers' wallets, payments and bank credits. It calls
`ledger` to record money and never keeps a balance of its own.

It implements two methods of `atlas.payments.v1.PaymentsService`
([the contract](../../contracts/proto/atlas/payments/v1/payments.proto)). The others answer `UNIMPLEMENTED`.

| Method | Does |
|---|---|
| `RegisterMarketplace` | Opens the marketplace's three accounts in the ledger, then stores their ids and the fee rule |
| `RegisterSeller` | Opens the seller's two accounts, then stores the wallet |

- `RegisterSeller` answers `INVALID_STATE` until the marketplace is registered, and does not call the ledger.
- Both are idempotent on the id. A repeat of a finished one writes `confirmed_at`, commits and answers without the
  ledger. A stored fee rule is never overwritten.
- A repeat of one that stopped half way asks the ledger again. It opens no account twice.
- A seller id that has a wallet in another marketplace answers `NOT_FOUND`.
- A refused request names each field in a `google.rpc.BadRequest`, beside the detail code `VALIDATION_FAILED`.

## Not built yet

- Payments: creating, reading and expiring them, and their events (slice 5).
- Bank credits, encryption with KMS and claim recovery (slice 6).
- Release and assignment (slice 7).
- The private signing key comes from the environment. Reading it from Secrets Manager is not built.

## Who may call

The [token rules of the ledger](../ledger/README.md#who-may-call) hold here, with the audience `payments`. The only
caller is `edge-api`. A key of `recon` arrives with milestone 4.

| Method | Scope | Roles |
|---|---|---|
| `RegisterMarketplace` | `platform` | `ops_admin`, `service` |
| `RegisterSeller`, `CreatePayment`, `ReleasePayment` | A marketplace | `marketplace_api` |
| `GetPayment`, `ListPayments` | A marketplace | `marketplace_api`, `marketplace_viewer`, `marketplace_admin` |
| `IngestBankCredit` | `platform` | `service` |
| `AssignBankCredit` | `platform` | `ops_agent` |

## Calls to the ledger

- Each call has a token of its own, signed by `payments`, with the caller's subject, role and scope.
- The deadline of the caller travels with the call. Without an earlier one it is 3 seconds.
- One attempt. Only `edge-api` retries.
- Round robin over the addresses of the name. A name is kept for 2 seconds at most, and a broken connection waits no
  longer than that before it is tried again.
- Each call carries the current trace. [`tools/trace-check.sh`](../../tools/trace-check.sh) does not cover `payments`
  until a route reaches it (slice 10).
- `atlas_ledger_answers_total` counts the calls by `method` and `status`.

| The ledger | Outcome in `payments` | `payments` answers |
|---|---|---|
| `ABORTED` | Busy: the same key after a short wait | `UNAVAILABLE` |
| `RESOURCE_EXHAUSTED` | Shed: not again at once | `RESOURCE_EXHAUSTED`, `OVERLOADED` |
| `DEADLINE_EXCEEDED` | Unknown: ask again with the same key | `DEADLINE_EXCEEDED` |
| `UNAVAILABLE`, `INTERNAL`, `UNKNOWN`, `CANCELLED` | Unknown | `UNAVAILABLE` |
| Anything else | A defect | `INTERNAL` |

The ledger's detail code is kept with the outcome.

## Database

The database `payments`, with the four roles of [the design](../../docs/03-architecture.md#46-database-roles).
[`db/init-roles.sh`](db/init-roles.sh) creates them on an empty PostgreSQL volume. **An older volume has none:** run
`make down` first.

| Table | Holds |
|---|---|
| `marketplace_accounts`, `fee_rules` | A marketplace's accounts in the ledger and its fee rule |
| `seller_wallets` | The two accounts of a seller |
| `payments`, `bank_credits`, `command_log`, `state_changes` | Used from slices 5 to 7 |
| `outbox` | Events to publish |

- Every table with a `marketplace_id`, and `command_log`, has row-level security with `FORCE`.
- `payments_tenant` sees the rows of the marketplace named in `atlas.marketplace_id` for the transaction. It has no
  right on `bank_credits`, and may only insert into `outbox`.
- `payments_checker` reads everything except `bank_credits.sender_account_encrypted`.
- No runtime role may delete a row.
- A use case gets the platform unit of work only if the [architecture test](src/test/java/dev/atlas/payments/architecture/ArchitectureRules.java) names it.
- Migrations: [V1](src/main/resources/db/migration/V1__tables.sql) the tables,
  [V2](src/main/resources/db/migration/V2__roles_and_row_level_security.sql) the rights and policies.

## Outbox relay

The [shared relay](../../libs/java/README.md#the-outbox-relay), to `payments.events.v1`.

- The key and the event's name are columns of the row.
- It is job number 1 of the leader locks of `payments`. Its session is named `payments:outbox-relay:<host name>`.
- Off unless `PAYMENTS_KAFKA_BOOTSTRAP_SERVERS` is set.
- Metrics: `atlas_outbox_oldest_unpublished_age_seconds` and `atlas_leader_lock_changes_total`.

## Environment variables

| Name | Needed by | Meaning |
|---|---|---|
| `ATLAS_PROFILE` | Service | `local`, `ci` or `kind` |
| `PAYMENTS_EDGE_API_PUBLIC_KEY` | Service | Ed25519 public key of `edge-api`, base64 of the DER form |
| `PAYMENTS_TOKEN_PRIVATE_KEY` | Service | Signs the calls to the ledger. Ed25519, base64 of the DER (PKCS#8) form |
| `PAYMENTS_LEDGER_ADDR` | Service | The ledger's gRPC address, `host:port` |
| `PAYMENTS_DB_URL` | Both | JDBC URL |
| `PAYMENTS_DB_USER`, `PAYMENTS_DB_PASSWORD` | Service | `payments_platform` |
| `PAYMENTS_DB_TENANT_USER`, `PAYMENTS_DB_TENANT_PASSWORD` | Service | `payments_tenant` |
| `PAYMENTS_DB_MIGRATOR_USER`, `PAYMENTS_DB_MIGRATOR_PASSWORD` | Migration step | `payments_migrator` |
| `PAYMENTS_DB_POOL_SIZE` | Service, optional | Default 6 |
| `PAYMENTS_DB_TENANT_POOL_SIZE` | Service, optional | Default 3 |
| `PAYMENTS_DB_CONNECTION_WAIT_MS` | Service, optional | Default 250 |
| `PAYMENTS_GRPC_PORT`, `PAYMENTS_OPS_PORT` | Service, optional | Default 9090 and 8081 |
| `PAYMENTS_GRPC_MAX_CONNECTION_AGE` | Service, optional | Default `5m` |
| `PAYMENTS_GRPC_MAX_CALLS_IN_FLIGHT` | Service, optional | Default 100 |
| `PAYMENTS_KAFKA_BOOTSTRAP_SERVERS` | Service, optional | Kafka's address. Empty: the relay is off |
| `PAYMENTS_LEADER_RETRY_INTERVAL` | Service, optional | Default `5s` |

A committed development key, public or private, stops the start outside `local` and `ci`.

## Run

- `make up` builds the image and starts it. Operations are on `127.0.0.1:8084`. gRPC stays inside the network.
- `migrate` applies the migrations and exits. `healthcheck` asks the instance in the same container.
- `GET /livez` and `GET /readyz` as on the [ledger](../ledger/README.md#ports-health-and-stopping). Readiness does not
  depend on the ledger or Kafka.
- Logs are JSON. A line written for a marketplace has `marketplace_id`.

## Build and test

From the repository root: `make test-java`, `make lint-java`, `make mutation`. The tests need Docker. A stand-in for
the ledger is in [`FakeLedger`](src/test/java/dev/atlas/payments/integration/FakeLedger.java).
