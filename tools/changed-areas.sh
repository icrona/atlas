#!/usr/bin/env bash
# The area variables are read by name at the end, with ${!area}.
# shellcheck disable=SC2034
# Says which areas of the repository changed since a base commit.
# Usage: tools/changed-areas.sh <base>
# Prints one "area=true|false" line per area, ready for $GITHUB_OUTPUT.
set -euo pipefail

base=${1:?usage: tools/changed-areas.sh <base>}

cd "$(git rev-parse --show-toplevel)"

docs=false
java=false
go=false
web=false
contracts=false
terraform=false
e2e=false
compose=false
workflows=false

# --no-renames lists a moved file as a deletion and an addition.
changed=$(git -c core.quotePath=false diff --name-only --no-renames "$base"...HEAD)
deleted=$(git -c core.quotePath=false diff --name-only --no-renames --diff-filter=D "$base"...HEAD)

while IFS= read -r path; do
  case $path in
    '') ;;
    # Documents never start a code job, whatever folder they are in.
    *.md) docs=true ;;
    .github/*) workflows=true ;;
    # Shared tooling. Every job that uses it must run.
    Makefile | versions.env | tools/*) workflows=true ;;
    # The invariant checker's tests apply the ledger's migrations and role script.
    services/ledger/src/main/resources/db/* | services/ledger/db/*) java=true go=true ;;
    # A shared library tests every service that uses it (ADR-0023).
    libs/java/*) java=true ;;
    services/ledger/* | services/payments/* | *.gradle.kts | gradle/* | gradle.properties | gradlew*) java=true ;;
    # Every image build uses it.
    .dockerignore) java=true go=true web=true ;;
    libs/go/* | services/edge-api/* | services/recon/* | services/webhook-dispatcher/* | sim/* | ops/invariant-checker/* | ops/loadgen/* | go.work*) go=true ;;
    web/*) web=true ;;
    # The Java, Go and console builds generate code from the contracts.
    contracts/*) contracts=true java=true go=true ;;
    infra/terraform/*) terraform=true ;;
    e2e/*) e2e=true ;;
    # The smoke job starts the stack. A change to a Dockerfile already runs it, as a Java, Go or web change.
    infra/compose/* | infra/observability/*) compose=true ;;
    # Compared with the code by "make lint-env".
    .env.example) compose=true ;;
  esac
done <<<"$changed"

# A deleted file can break a link in a document that did not change.
if [[ -n $deleted ]]; then
  docs=true
fi

# A change to the pipeline or its tools runs every area.
if [[ $workflows == true ]]; then
  docs=true java=true go=true web=true contracts=true terraform=true e2e=true compose=true
fi

for area in docs java go web contracts terraform e2e compose workflows; do
  echo "$area=${!area}"
done
