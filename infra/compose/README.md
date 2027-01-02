# The Compose stack

Run the `make` targets from the repository root.

| Command | Does |
|---|---|
| `make up` | Builds the images, starts the `core`, `obs` and `ui` profiles and waits until they are healthy. With a LocalStack token set, also `cloud`. |
| `make cloud-up` | Starts the `cloud` profile alone and applies [Terraform](../terraform/README.md) |
| `make spike` | Checks the cloud resources. It restarts LocalStack. |
| `make up-core` | The same with `core` only: no console, and the services export no telemetry |
| `make ps` | Lists the containers |
| `make logs` | Shows the last log lines. `make logs ARGS=--follow` keeps reading. |
| `make smoke` | Checks the running stack. It stops and restarts `ledger` and `postgres`. |
| `make trace-check` | Checks that one request is one trace across both services and the database. Needs `make up`. |
| `make e2e` | Opens the console in a browser and checks the balance. Needs `make up` and [Node](../../e2e/README.md). |
| `make invariants` | Runs [the invariant checker](../../ops/invariant-checker/README.md) once on the ledger's database. Needs a running `postgres`. |
| `make down` | Removes the containers and volumes of the project `atlas`, and nothing else |

For any other Compose command use `tools/compose.sh`, for example `tools/compose.sh --profile core restart ledger`.
It sets the project name and reads `.env` (if there is one), `versions.env` and `dev.env`.

A service gets its telemetry endpoint from `make up`. If Compose recreates `ledger`, `payments` or `edge-api` by hand, export
`ATLAS_OTLP_ENDPOINT=http://otel-collector:4318` first, or it runs without telemetry.

`make up-core` after `make up` leaves the `obs` and `ui` containers running. Use `make down` first for the lean stack alone.

## Profiles

| Profile | Starts | State |
|---|---|---|
| `core` | `postgres`, `ledger-migrate`, `ledger`, `payments-migrate`, `payments`, `edge-migrate`, `edge-api`, `bank-sim` | Built |
| `obs` | [The telemetry stack](../observability/README.md) | Built |
| `ui` | [The console](../../web/README.md) | Built |
| `cloud` | LocalStack and the [Terraform apply](../terraform/README.md) | Built. Needs a token. |
| `tools` | [The invariant checker](../../ops/invariant-checker/README.md), one run at a time | Built. `make up` does not start it. |

The [design](../../docs/05-operations-view.md#6-compose-profiles) puts LocalStack in `core`, because later services
need it. No service needs it in milestone 1, so it has its own profile until one does. That keeps `make up` usable
without a LocalStack token for now: it says whether it started `cloud`. `make up-core` never does.

## Start order

1. `postgres` starts. On an empty volume it creates the databases `ledger`, `payments` and `edge`, each with its roles.
2. `ledger-migrate`, `payments-migrate` and `edge-migrate` apply the migrations under the migrator roles, and exit.
3. `ledger` starts only after its migration succeeded.
4. `payments` starts after `payments-migrate`. It does not wait for the ledger.
5. `edge-api` starts after `edge-migrate`. It does not wait for the ledger: without it its route answers 503 or 504.
6. `console` waits for nothing. Without `edge-api` the page shows an error.
7. With `cloud`, after the rest is healthy: `localstack` starts, then `terraform-apply` applies, checks and exits.

**A volume from before `edge` or `payments` existed.** The role scripts run only on an empty volume, so a migration fails on an
older one. Run `make down` once, then `make up`.

## Ports

All on 127.0.0.1. Change a port in `dev.env`, or set the variable in your shell.

| Port | Variable | Is |
|---|---|---|
| 8090 | `ATLAS_CONSOLE_PORT` | The console, with `ui` |
| 8080 | `ATLAS_EDGE_API_PORT` | `edge-api` API |
| 8082 | `ATLAS_EDGE_API_OPS_PORT` | `edge-api` operations: `/livez`, `/readyz` |
| 8081 | `ATLAS_LEDGER_OPS_PORT` | `ledger` operations |
| 8084 | `ATLAS_PAYMENTS_OPS_PORT` | `payments` operations |
| 15432 | `ATLAS_POSTGRES_PORT` | PostgreSQL, for debugging |
| 3000 | `ATLAS_GRAFANA_PORT` | Grafana, with `obs` |
| 4566 | `ATLAS_LOCALSTACK_PORT` | LocalStack, with `cloud` |

Inside the network `atlas`, services reach each other by name: `postgres:5432`, `ledger:9090`, `payments:9090`,
`edge-api:8080`.

## Configuration

- [`dev.env`](dev.env) holds the development defaults, so a fresh clone needs no other file.
- Its passwords and token key pairs are public. They are for this stack only.
- A variable set in your shell wins over `dev.env`.
- The root `.env` is optional and git-ignored. It holds `LOCALSTACK_AUTH_TOKEN`, which only `localstack` gets.
  `dev.env` wins over it for every variable that `dev.env` sets, so change those in your shell.
- `ATLAS_ENV_FILE=/dev/null` runs as if there were no `.env`.
- [`.env.example`](../../.env.example) lists every variable.

## Database connections

PostgreSQL allows 100. One instance of `ledger` uses up to 12 (9 pooled, 1 for readiness, 2 leader sessions), and one of
`payments` up to 11 (9 pooled, 1 for readiness, 1 leader session).

## Reset

```sh
make down && make up
```

`make down` removes the database volume. The next start is a new, empty database.

## Containers

| Container | Memory limit |
|---|---|
| `postgres` | 384 MB |
| `ledger` | 512 MB |
| `ledger-migrate` | 384 MB, and it exits |
| `payments` | 512 MB |
| `payments-migrate` | 384 MB, and it exits |
| `edge-api` | 64 MB |
| `invariant-checker` | 128 MB, and it exits |
| `console` | 64 MB |
| `otel-collector` | 128 MB |
| `tempo` | 192 MB |
| `prometheus` | 192 MB |
| `loki` | 192 MB |
| `grafana` | 256 MB |
| `localstack` | 768 MB |
| `terraform-apply` | 512 MB, and it exits |

- Each one runs with no capabilities and `no-new-privileges`, as a non-root user with a read-only root file system.
  `localstack` is the exception: its image runs as root and writes to its own file system.
- They restart unless you stop them. `ledger-migrate`, `payments-migrate`, `terraform-apply` and `localstack` never restart.

## A Docker that is not at the default socket

Tell the Docker command where it is, for example with Colima:

```sh
export DOCKER_HOST="unix://$HOME/.colima/default/docker.sock"
```

A Docker context set with `docker context use` works too.

Colima shares only your home folder with its virtual machine by default. Clone the repository under it: elsewhere the
containers cannot mount their configuration files, and `make up` fails with "not a directory".
