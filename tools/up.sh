#!/usr/bin/env bash
# "make up": builds the images, starts the core profile and waits until it is healthy.
set -euo pipefail

cd "$(dirname "$0")/.."

compose() { tools/compose.sh --profile core "$@"; }

if ! docker compose version >/dev/null 2>&1; then
  echo "make up needs Docker with the Compose plugin: 'docker compose version' failed." >&2
  exit 1
fi
if ! docker info >/dev/null 2>&1; then
  echo "make up cannot reach Docker. Is it running? For another socket see infra/compose/README.md." >&2
  exit 1
fi

fail() {
  echo >&2
  compose ps --all >&2 || true
  compose logs --tail 40 >&2 || true
  echo >&2
  echo "make up failed: $1" >&2
  echo "The table and the logs above say which container. 'make down' removes what was started." >&2
  exit 1
}

compose build || fail "an image did not build."
# Returns when every container is healthy. The ledger waits for the migration to have succeeded.
compose up --detach --no-build --remove-orphans --wait --wait-timeout 300 ||
  fail "a container did not become healthy, or the migration failed."

api=$(compose port edge-api 8080)
edge_ops=$(compose port edge-api 8082)
ledger_ops=$(compose port ledger 8081)
postgres=$(compose port postgres 5432)

cat <<END

The core stack is up and the migration has completed.

  edge-api API          http://$api
  edge-api operations   http://$edge_ops/readyz
  ledger operations     http://$ledger_ops/readyz
  PostgreSQL            $postgres  (development passwords: infra/compose/dev.env)

Try:
  curl -i http://$api/dev/v1/accounts/00000000-0000-7000-8000-000000000001/balance

Not part of it yet: telemetry, the console and Terraform.
END
