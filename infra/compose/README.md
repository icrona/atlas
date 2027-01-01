# The Compose stack

Run the `make` targets from the repository root.

| Command | Does |
|---|---|
| `make up` | Builds the images, starts the `core` profile and waits until every container is healthy |
| `make ps` | Lists the containers |
| `make logs` | Shows the last log lines. `make logs ARGS=--follow` keeps reading. |
| `make smoke` | Checks the running stack. It stops and restarts `ledger` and `postgres`. |
| `make down` | Removes the containers and volumes of the project `atlas`, and nothing else |

For any other Compose command use `tools/compose.sh`, for example `tools/compose.sh --profile core restart ledger`.
It sets the project name and reads `versions.env` and `dev.env`.

## Profiles

| Profile | Starts | State |
|---|---|---|
| `core` | `postgres`, `ledger-migrate`, `ledger`, `edge-api` | Built |
| `obs` | The telemetry stack | Not yet |
| `ui` | The console | Not yet |
| `cloud` | LocalStack and the Terraform apply | Not yet |

The [design](../../docs/05-operations-view.md#6-compose-profiles) puts LocalStack in `core`, because later services
need it. No service needs it in milestone 1, so it has its own profile until one does. That keeps `make up` free of
the LocalStack token for now.

## Start order

1. `postgres` starts. On an empty volume it creates the `ledger` database and its two roles.
2. `ledger-migrate` applies the migrations under the migrator role, and exits.
3. `ledger` starts only after the migration succeeded.
4. `edge-api` waits for nothing. Without the ledger its route answers 503 or 504.

## Ports

All on 127.0.0.1. Change a port in `dev.env`, or set the variable in your shell.

| Port | Variable | Is |
|---|---|---|
| 8080 | `ATLAS_EDGE_API_PORT` | `edge-api` API |
| 8082 | `ATLAS_EDGE_API_OPS_PORT` | `edge-api` operations: `/livez`, `/readyz` |
| 8081 | `ATLAS_LEDGER_OPS_PORT` | `ledger` operations |
| 15432 | `ATLAS_POSTGRES_PORT` | PostgreSQL, for debugging |

Inside the network `atlas`, services reach each other by name: `postgres:5432`, `ledger:9090`.

## Configuration

- [`dev.env`](dev.env) holds the development defaults, so a fresh clone needs no other file.
- Its passwords are public. They are for this stack only.
- A variable set in your shell wins over `dev.env`.
- The root `.env` is not read.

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
| `edge-api` | 64 MB |

- Each one runs as a non-root user, with a read-only root file system, no capabilities and `no-new-privileges`.
- They restart unless you stop them. `ledger-migrate` never restarts.

## A Docker that is not at the default socket

Tell the Docker command where it is, for example with Colima:

```sh
export DOCKER_HOST="unix://$HOME/.colima/default/docker.sock"
```

A Docker context set with `docker context use` works too.
