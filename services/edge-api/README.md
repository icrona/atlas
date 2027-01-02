# edge-api

The front door of Atlas. In milestone 1 it serves one route and calls one service.

`GET /dev/v1/accounts/{accountId}/balance` ([the contract](../../contracts/openapi/edge-api.yaml)) reads a balance
from [`ledger`](../ledger/README.md) over gRPC.

The contract also fixes the `/v1` routes and `/bank/v1/credit-notifications`. They are not served yet and answer 404.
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

## The internal token

Each attempt carries a new JWT, signed with EdDSA (Ed25519), that lives 60 seconds: `iss` `edge-api`, `aud` `ledger`,
`sub` `dev-route`, `role` `ops_admin`, `scope` `platform`. There is no signed-in user yet. The role is the one the
development routes require.

- The standard library signs it. `edge-api` never reads a token, so a JWT library would add little.
- The private key comes from the environment in this milestone. In production it would come from Secrets Manager. That
  is not built.
- The key in [`infra/compose/dev.env`](../../infra/compose/dev.env) is a public development value. With it, the start
  fails in any profile but `local` and `ci`.

## Layout

| Path | Holds |
|---|---|
| `cmd/edge-api` | Wiring, start, stop and the health check command |
| `internal/domain` | `Account`, `Money`. Standard library only. |
| `internal/app` | The use case "get balance" and the port to the ledger |
| `internal/adapter/http` | The REST and operations routes |
| `internal/adapter/grpc` | The ledger client |
| `internal/adapter/telemetry` | OpenTelemetry setup and the trace ids in the logs |
| `internal/config` | Configuration from the environment |
| `internal/gen` | Generated from `contracts/`. Not committed. |

A linter rule fails the build when a dependency points the wrong way. `tools/lint-go.sh` proves the rule: it lints a
copy of the module with the wrong imports in [`testdata/boundaries`](testdata/boundaries) and expects a refusal.

## Configuration

| Name | Default | Meaning |
|---|---|---|
| `ATLAS_PROFILE` | Required | `local`, `ci` or `kind` |
| `EDGE_API_LEDGER_ADDR` | Required | `host:port` of the ledger's gRPC server, for example `ledger:9090` |
| `EDGE_API_TOKEN_PRIVATE_KEY` | Required | Ed25519 private key that signs the token, base64 of the DER (PKCS#8) form |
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
  - `GET /readyz` answers 200 unless the service is stopping. It does not depend on `ledger`.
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
