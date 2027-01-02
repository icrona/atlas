#!/usr/bin/env bash
# "make up": builds the images, starts the core, obs and ui profiles and waits until they are healthy. With
# LOCALSTACK_AUTH_TOKEN set, it then starts the cloud profile and applies Terraform (tools/cloud.sh).
# "make up-core" runs "tools/up.sh core": the core profile only, no console, and the services export no telemetry.
set -euo pipefail

cd "$(dirname "$0")/.."

case "${1:-all}" in
  all)
    profiles=(--profile core --profile obs --profile ui)
    export ATLAS_OTLP_ENDPOINT=http://otel-collector:4318
    with_console=true
    ;;
  core)
    profiles=(--profile core)
    export ATLAS_OTLP_ENDPOINT=
    with_console=false
    ;;
  *)
    echo "usage: tools/up.sh [core]" >&2
    exit 2
    ;;
esac

compose() { tools/compose.sh "${profiles[@]}" "$@"; }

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
  echo "New databases and roles are created only on a fresh volume: after an upgrade, run 'make down' first." >&2
  exit 1
}

compose build || fail "an image did not build."
# Returns when every container is healthy. The ledger waits for the migration to have succeeded.
compose up --detach --no-build --remove-orphans --wait --wait-timeout 300 ||
  fail "a container did not become healthy, or the migration failed."

# The Collector has no health check of its own. Grafana's image has curl, and is inside the same network.
if [[ -n $ATLAS_OTLP_ENDPOINT ]]; then
  deadline=$((SECONDS + 60))
  until compose exec -T grafana curl --fail --silent --noproxy '*' --output /dev/null http://otel-collector:13133/; do
    ((SECONDS < deadline)) || fail "the Collector did not answer its health check within 60 seconds."
    sleep 1
  done
fi

# No service needs LocalStack yet, so the stack is useful without a token, and CI runs it that way.
if [[ $with_console == false ]]; then
  cloud="not started: 'make up-core' never starts it."
elif tools/cloud.sh token-set; then
  echo
  echo "LOCALSTACK_AUTH_TOKEN is set: starting the cloud part."
  tools/cloud.sh up || fail "the cloud part did not start or apply."
  cloud="LocalStack is up and Terraform is applied."
else
  cloud="not started: LOCALSTACK_AUTH_TOKEN is not set. See README.md, section \"The cloud part\"."
fi

api=$(compose port edge-api 8080)
edge_ops=$(compose port edge-api 8082)
ledger_ops=$(compose port ledger 8081)
payments_ops=$(compose port payments 8081)
postgres=$(compose port postgres 5432)

cat <<END

The stack is up and the migration has completed.

END
if [[ $with_console == true ]]; then
  echo "  Console               http://$(compose port console 8080)"
fi
cat <<END
  edge-api API          http://$api
  edge-api operations   http://$edge_ops/readyz
  ledger operations     http://$ledger_ops/readyz
  payments operations   http://$payments_ops/readyz
  PostgreSQL            $postgres  (development passwords: infra/compose/dev.env)
END
if [[ -n $ATLAS_OTLP_ENDPOINT ]]; then
  echo "  Grafana               http://$(compose port grafana 3000)  (no login; how to use it: infra/observability/README.md)"
fi
cat <<END

Try:
  curl -i http://$api/dev/v1/accounts/00000000-0000-7000-8000-000000000001/balance

Cloud part (LocalStack and Terraform): $cloud
END
