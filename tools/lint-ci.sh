#!/usr/bin/env bash
# "make lint-ci": actionlint on the workflows and shellcheck on every tracked shell script. Needs Docker.
set -euo pipefail

cd "$(dirname "$0")/.."

# shellcheck source=/dev/null
. ./versions.env

echo "actionlint"
# Only .github is mounted. The files are named, because there is no repository in the container to look for.
docker run --rm --network none --volume "$PWD/.github:/repo/.github:ro" --workdir /repo \
  "$ACTIONLINT_IMAGE" -color .github/workflows/*.yml

echo "shellcheck"
scripts=()
while IFS= read -r script; do
  scripts+=("$script")
done < <(git ls-files --cached --others --exclude-standard '*.sh')
docker run --rm --network none --volume "$PWD:/repo:ro" --workdir /repo "$SHELLCHECK_IMAGE" "${scripts[@]}"
