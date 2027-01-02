# edge-api

The front door of Atlas. It serves one route and calls one service. It also has its own database and the two signature
checks, which are switched on by [a setting](#the-store-and-the-signature-checks).

`GET /dev/v1/accounts/{accountId}/balance` ([the contract](../../contracts/openapi/edge-api.yaml)) reads a balance
from [`ledger`](../ledger/README.md) over gRPC.

The contract also fixes the `/v1` routes and `/bank/v1/credit-notifications`. They are not served yet. They answer 404,
or 401 for a request without a good signature when the store is on.
`oapi-codegen.yaml` lists them under `exclude-operation-ids`. Removing a line makes the build ask for the handler.

- The route exists only when `ATLAS_PROFILE` is `local` or `ci`. Otherwise it answers 404.
- The call to `ledger` has a deadline of 3 seconds.
- A call that `ledger` answers "unavailable" is tried once more, after a random wait below 100 ms, within the same
  deadline. No other answer is retried. In any 10 seconds at most 10 percent of the calls, or 3 calls, whichever is
  greater, are retried
  ([calls between services](../../docs/03-architecture.md#73-calls-between-services)).
- The ledger's name is looked up every 2 seconds, so a ledger that is back after a long outage is found within a few
  seconds.
- Errors are `application/problem+json`. A caller branches on `code`.
- Every answer of the API port has the header `X-Trace-Id`: the trace id of the request, 32 hex digits. `trace_id` in
  an error body has the same value.

| Case | Status | `code` |
|---|---|---|
| The id is not a UUID | 400 | `VALIDATION_FAILED`, with `errors` |
| Unknown account, or unknown path or method | 404 | `NOT_FOUND` |
| A defect | 500 | `INTERNAL` |
| `ledger` cannot be reached | 503, with `Retry-After` | `UNAVAILABLE` |
| `ledger` shed the call | 503, with `Retry-After` of 1 second. Not retried. | `OVERLOADED` |
| `ledger` did not answer in time | 504 | `DEADLINE_EXCEEDED` |
| The caller hung up first | 499, for the metrics only | None |

## The store and the signature checks

Off unless `EDGE_API_DB_URL` is set. Then `edge-api`:

- keeps marketplaces, sellers, API keys, attention items, its command log and its inbox in the database `edge`. The
  migrations are goose's, the queries sqlc's;
- reads its token key and the bank's secret from Secrets Manager at start, and does not start without them;
- checks the signature on every path under `/v1/` and `/bank/v1/`
  ([the scheme](../../docs/04-system-design.md#1-public-api));
- is ready only when the database is reachable and its schema is current.

The Compose stack creates and migrates the database but does not switch the store on: LocalStack is not in `core` yet.

**API keys.** The key id is `atlak_` and 32 hex digits. The secret is `atlsk_` and 43 characters, random, shown once.
It is not hashed: an HMAC check needs the secret itself. It is stored envelope encrypted (a KMS data key per value,
AES-256-GCM, the key id as additional data). A decrypted secret stays in memory for at most 60 seconds. The key's row
is read on every request, so a revocation or a suspension counts at once. A marketplace has at most five active keys.

**Order of the checks.** Body size (64 KB), then the signature, then the marketplace's state. A suspended marketplace
may read and may not command.

| Case | Status | `code` |
|---|---|---|
| Body over 64 KB | 413 | `PAYLOAD_TOO_LARGE` |
| Signature missing, unreadable, wrong or older or newer than five minutes; key unknown or revoked | 401 | `INVALID_SIGNATURE` |
| `Idempotency-Key` or `Bank-Message-Id` with other characters than letters, digits, `-` and `_`, or over 64 | 400 | `VALIDATION_FAILED` |
| A command of a suspended marketplace | 403 | `MARKETPLACE_SUSPENDED` |
| KMS or the database cannot be reached, or a row stays locked past `lock_timeout` | 503, with `Retry-After` | `UNAVAILABLE` |
| The request's three seconds passed | 504 | `DEADLINE_EXCEEDED` |
| The caller hung up | 499, for the metrics only | None |
| Every database connection is taken | 503, with `Retry-After` | `OVERLOADED` |

**Logs.** A refusal is logged with its reason, the method, the path without its query, and the key id when it has the
form of one. A secret, a signature, a body and an idempotency key are never logged.

| Variable | Default | Meaning |
|---|---|---|
| `EDGE_API_DB_URL` | Off | `postgres://host:port/edge`, without a password |
| `EDGE_API_DB_USER` | `edge_app` | The runtime role |
| `EDGE_API_DB_PASSWORD` | None | Its password. Outside `local` and `ci` it may not be empty or a committed one. |
| `EDGE_API_DB_POOL_SIZE` | 8 | Connections of one instance, beside one for readiness |
| `EDGE_API_KMS_KEY_ID` | `alias/atlas-api-secrets` | The KMS key of the API secrets |
| `EDGE_API_TOKEN_KEY_SECRET_ID` | `atlas/edge-api/token-signing-key` | The token key, in Secrets Manager |
| `EDGE_API_BANK_SECRET_ID` | `atlas/bank/api-signing-secret` | The bank's secret, in Secrets Manager. Outside `local` and `ci`: at least 32 bytes, not the committed one. |

The AWS region, endpoint and credentials come from the standard `AWS_*` variables. `edge-api migrate` applies the
migrations and ends. It takes `EDGE_API_DB_URL`, `EDGE_API_DB_MIGRATOR_USER` and `EDGE_API_DB_MIGRATOR_PASSWORD`.

## What this slice protects

It protects the signature and the five-minute window, and no more.

- A request replayed inside the window verifies again. Idempotency, in slices 9 and 10, is what gives it no second
  effect. A `POST` without `Idempotency-Key` passes the signature check with an empty place and must be refused there.
- `Bank-Message-Id` is signed and not deduplicated. The bank reference in `payments` does that.
- A revocation counts at once, because the key's row is read on every request. The cached secret does not delay it.
- An API key does not expire. It works until it is revoked.
- While KMS is down, a real key id whose secret is not in memory answers 503 and an unknown id answers 401. So the
  answers say which ids exist. This is accepted: a key id has 128 random bits, so there is nothing to search.
- Every route under `/v1` and `/bank/v1` is mounted behind its guard. A test walks the contract and expects 401 for
  each unsigned operation, served or not: an unsigned caller does not learn which paths exist.

## The internal token

Each attempt carries a new JWT, signed with EdDSA (Ed25519), that lives 60 seconds: `iss` `edge-api`, `aud` `ledger`,
`sub` `dev-route`, `role` `ops_admin`, `scope` `platform`. There is no signed-in user yet. The role is the one the
development routes require.

- The standard library signs it. `edge-api` never reads a token, so a JWT library would add little.
- The private key comes from Secrets Manager when the store is on, and from the environment when it is off.
- The key in [`infra/compose/dev.env`](../../infra/compose/dev.env) is a public development value. With it, the start
  fails in any profile but `local` and `ci`.

## Layout

| Path | Holds |
|---|---|
| `cmd/edge-api` | Wiring, start, stop and the health check command |
| `internal/domain` | `Account`, `Money`, API keys, the signature scheme. Standard library only. |
| `internal/app` | The use cases: get balance, create an API key, check a signature. Their ports. |
| `internal/adapter/http` | The REST and operations routes |
| `internal/adapter/grpc` | The ledger client |
| `internal/adapter/postgres` | The `edge` database: migrations and queries |
| `internal/adapter/kms`, `internal/adapter/secrets` | Envelope encryption; reading secrets |
| `db/init-roles.sh` | The database and its three roles |
| `internal/adapter/telemetry` | OpenTelemetry setup and the trace ids in the logs |
| `internal/config` | Configuration from the environment |
| `internal/gen` | Generated from `contracts/` and from the queries. Not committed. |

A linter rule fails the build when a dependency points the wrong way. `tools/lint-go.sh` proves the rule: it lints a
copy of the module with the wrong imports in [`testdata/boundaries`](testdata/boundaries) and expects a refusal.

## Configuration

| Name | Default | Meaning |
|---|---|---|
| `ATLAS_PROFILE` | Required | `local`, `ci` or `kind` |
| `EDGE_API_LEDGER_ADDR` | Required | `host:port` of the ledger's gRPC server, for example `ledger:9090` |
| `EDGE_API_TOKEN_PRIVATE_KEY` | Required without a store | Ed25519 private key that signs the token, base64 of the DER (PKCS#8) form |
| `EDGE_API_HTTP_ADDR` | `:8080` | The API port |
| `EDGE_API_OPS_ADDR` | `:8082` | The operations port |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | Empty | Where traces, metrics and logs go (OTLP over HTTP), for example `http://otel-collector:4318`. Empty: nothing is exported. Requests still get trace ids. |

When the endpoint is set, the SDK also reads OpenTelemetry's other variables, such as `OTEL_SERVICE_NAME`
(default `edge-api`) and `OTEL_METRIC_EXPORT_INTERVAL`.

A missing or wrong value stops the start and names the variable.

## Ports, health and stopping

- 8080: the API.
- 8082: operations.
  - `GET /livez` answers 200 while the process answers. It checks nothing else.
  - `GET /readyz` answers 200 unless the service is stopping. It does not depend on `ledger`. With the store on it
    also asks for the database and its schema.
- On SIGTERM or SIGINT, `/readyz` fails and the API port closes to new connections. Requests in flight have 25 seconds
  to finish. Then the connection to `ledger` closes.
- gRPC to `ledger` is plaintext inside the network. Each call carries a signed token.
- Logs are JSON on standard output. No request or response bodies.

## Telemetry

- Every request on the API port starts a new trace. A caller's `traceparent` is recorded as a link, not used as the
  parent ([ADR-0015](../../docs/adr/0015-observability-with-opentelemetry-and-grafana.md)). The operations port is not
  traced.
- The trace context goes on to `ledger` in the gRPC metadata.
- Metrics: request duration and count per route and status, and the same for calls to `ledger`.
- A log line written during a request has `trace_id` and `span_id`. With export on, logs also go over OTLP.

## Build and test

Run these from the repository root. You need the Go version in `go.mod` and Docker.

| Command | Does |
|---|---|
| `make generate-go` | Writes `internal/gen/`. Run it before using `go` directly or opening an editor. |
| `make test-go` | Generation, then all tests with the race detector |
| `make lint-go` | Generation, `gofmt`, `go vet`, `golangci-lint` and the import-boundary proof |

## Image

```sh
docker build -f services/edge-api/Dockerfile -t atlas/edge-api .
```

It has no shell and runs as a non-root user. `/edge-api healthcheck` calls `/readyz` of the instance in the same
container and exits 0 or 1.

## Not yet

- Login, signatures, rate limits and the public API.
