#!/usr/bin/env bash
# docker compose for this repository's stack: always the project "atlas", this file and these env files.
# Usage: tools/compose.sh <compose arguments>
set -euo pipefail

cd "$(dirname "$0")/.."

# The root .env is not read: nothing in the stack needs a personal secret yet.
exec docker compose --project-name atlas --file infra/compose/compose.yaml \
  --env-file versions.env --env-file infra/compose/dev.env "$@"
