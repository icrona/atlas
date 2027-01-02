#!/usr/bin/env bash
# Lint and breaking-change checks for contracts/. Needs Docker.
# Usage: tools/contracts.sh lint
#        tools/contracts.sh breaking <base>
# The tools run from the images pinned in versions.env, with no network.
set -euo pipefail

root=$(git rev-parse --show-toplevel)
cd "$root"
# shellcheck source=/dev/null
. ./versions.env

# run <image> <folder mounted at /work> [docker options] -- <arguments>
run() {
  local image=$1 folder=$2
  shift 2
  local options=()
  while [[ $1 != -- ]]; do
    options+=("$1")
    shift
  done
  shift
  docker run --rm --network none --user "$(id -u):$(id -g)" --env HOME=/tmp \
    --volume "$folder:/work:ro" --workdir /work \
    ${options[@]+"${options[@]}"} "$image" "$@"
}

lint() {
  local failed=0
  echo "protobuf lint"
  run "$BUF_IMAGE" "$root/contracts" -- lint || failed=1

  echo "OpenAPI lint"
  run "$REDOCLY_IMAGE" "$root/contracts" \
    --env REDOCLY_TELEMETRY=off --env REDOCLY_SUPPRESS_UPDATE_NOTICE=true -- \
    lint --config redocly.yaml openapi/*.yaml || failed=1

  return $failed
}

breaking() {
  local base=$1 commit failed=0
  # Compare with the point where this branch left the base.
  if ! commit=$(git merge-base "$base" HEAD); then
    echo "Cannot find a common commit with '$base'." >&2
    return 1
  fi

  mkdir -p tmp
  previous=$(mktemp -d "$root/tmp/contracts.XXXXXX")
  trap 'rm -rf "$previous"' EXIT
  local earlier
  earlier=$(git ls-tree -r --name-only "$commit" -- contracts)
  if [[ -n $earlier ]]; then
    git archive "$commit" contracts | tar -x -C "$previous"
  fi

  if grep -q '\.proto$' <<<"$earlier"; then
    echo "protobuf breaking changes against $base"
    run "$BUF_IMAGE" "$root/contracts" --volume "$previous/contracts:/previous:ro" -- \
      breaking --against /previous || failed=1
  else
    echo "protobuf: '$base' has no earlier version. Nothing to compare."
  fi

  local old file found=0
  for old in "$previous"/contracts/openapi/*.yaml; do
    [[ -e $old ]] || continue
    found=1
    file=openapi/${old##*/}
    echo "OpenAPI breaking changes in $file against $base"
    if [[ ! -f contracts/$file ]]; then
      echo "contracts/$file was removed or renamed." >&2
      failed=1
      continue
    fi
    # Warnings fail too: removing an optional response field is only a warning.
    run "$OASDIFF_IMAGE" "$root/contracts" --volume "$previous/contracts:/previous:ro" -- \
      breaking --fail-on WARN --allow-external-refs=false --err-ignore /work/oasdiff-ignore.txt \
      "/previous/$file" "/work/$file" || failed=1
  done
  if [[ $found == 0 ]]; then
    echo "OpenAPI: '$base' has no earlier version. Nothing to compare."
  fi

  return $failed
}

case ${1:-} in
  lint) lint ;;
  breaking) breaking "${2:?usage: tools/contracts.sh breaking <base>}" ;;
  *)
    echo "usage: tools/contracts.sh lint | breaking <base>" >&2
    exit 2
    ;;
esac
