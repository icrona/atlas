#!/usr/bin/env bash
# The Compose profile "cloud": LocalStack, and Terraform applied to it.
# Usage: tools/cloud.sh up         "make cloud-up": start, apply, and check that a second apply would change nothing
#        tools/cloud.sh token-set  exit 0 when LOCALSTACK_AUTH_TOKEN has a value, 1 when not; prints nothing
set -euo pipefail

cd "$(dirname "$0")/.."

compose() { tools/compose.sh --profile cloud "$@"; }

# Asks Compose, so that the shell, .env and quoting count exactly as they do for the container. The list holds the
# token's value: it goes into grep and nowhere else. grep reads all of it, so that Compose never gets a broken pipe.
token_set() {
  compose config --environment | grep -E '^LOCALSTACK_AUTH_TOKEN=.' >/dev/null
}

up() {
  if ! docker info >/dev/null 2>&1; then
    echo "make cloud-up cannot reach Docker. Is it running? For another socket see infra/compose/README.md." >&2
    exit 1
  fi
  if ! token_set; then
    cat >&2 <<'END'
LOCALSTACK_AUTH_TOKEN is not set, so LocalStack cannot start.
Get a free token and put it in the file .env at the root of the repository, or export it in your shell.
How: README.md, section "The cloud part".
END
    exit 1
  fi

  compose build terraform-apply
  if ! compose up --detach --wait --wait-timeout 300 localstack; then
    echo >&2
    # In case LocalStack repeats the token in a message about it.
    compose logs --tail 40 localstack 2>&1 | sed -E 's/ls-[A-Za-z0-9-]{8,}/ls-[hidden]/g' >&2 || true
    echo "LocalStack did not become healthy. A wrong or expired token is the usual reason." >&2
    exit 1
  fi
  compose run --rm terraform-apply apply
  echo
  echo "Checking that applying again would change nothing."
  compose run --rm terraform-apply check
  echo
  echo "LocalStack is up on http://$(compose port localstack 4566) and Terraform is applied."
}

case ${1:-} in
  up) up ;;
  token-set) token_set ;;
  *)
    echo "usage: tools/cloud.sh up | token-set" >&2
    exit 2
    ;;
esac
