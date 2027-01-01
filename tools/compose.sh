#!/usr/bin/env bash
# docker compose for this repository's stack: always the project "atlas", this file and these env files.
# Usage: tools/compose.sh <compose arguments>
set -euo pipefail

cd "$(dirname "$0")/.."

# The optional root .env holds personal values, today only LOCALSTACK_AUTH_TOKEN. It comes first, so that the
# development values of dev.env win over the empty entries of a copied .env.example. dev.env must not name the token.
# ATLAS_ENV_FILE reads another file instead, for example /dev/null to run as someone without a .env.
env_file=${ATLAS_ENV_FILE:-.env}
personal=()
if [[ -e $env_file ]]; then
  personal=(--env-file "$env_file")
fi

exec docker compose --project-name atlas --file infra/compose/compose.yaml \
  ${personal[@]+"${personal[@]}"} --env-file versions.env --env-file infra/compose/dev.env "$@"
