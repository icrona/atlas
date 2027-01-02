#!/usr/bin/env bash
# Format, vet, lint and import-boundary checks for the Go modules. Needs Docker and the generated code.
# Usage: tools/lint-go.sh
set -euo pipefail

root=$(git rev-parse --show-toplevel)
# shellcheck source=/dev/null
. "$root/versions.env"
modules=(ops/invariant-checker ops/loadgen sim/bank-sim libs/go services/edge-api)

# Format and vet, then fetch the modules: the linter runs with no network.
prepare() {
  cd "$root/$1"
  echo "gofmt and go vet: $1"
  local unformatted
  unformatted=$(gofmt -l .)
  if [[ -n $unformatted ]]; then
    printf 'Not formatted with gofmt:\n%s\n' "$unformatted" >&2
    exit 1
  fi
  go vet ./...
  go mod download
}

for module in "${modules[@]}"; do
  prepare "$module"
done

modcache=$(go env GOMODCACHE)
mkdir -p "$root/tmp/golangci"

# golangci <folder to mount> <folder of the module>, both from the root. libs/go is mounted too, because a service
# builds it from source.
golangci() {
  local mounts=(--volume "$root/$1:/work/$1:ro")
  if [[ $1 != libs/go ]]; then
    mounts+=(--volume "$root/libs/go:/work/libs/go:ro")
  fi
  docker run --rm --network none --user "$(id -u):$(id -g)" --env HOME=/tmp \
    --env GOTOOLCHAIN=local --env GOPROXY=off --env GOFLAGS=-buildvcs=false \
    --env GOMODCACHE=/modcache --env GOCACHE=/cache/go --env GOLANGCI_LINT_CACHE=/cache/lint \
    --volume "$modcache:/modcache:ro" --volume "$root/tmp/golangci:/cache" \
    "${mounts[@]}" --workdir "/work/$2" \
    "$GOLANGCI_LINT_IMAGE" golangci-lint run ./...
}

echo "golangci-lint"
for module in "${modules[@]}"; do
  golangci "$module" "$module"
done

# The proof that the boundary rules fail: a copy of each module with a wrong import must not pass.
echo "import-boundary proof"
for adapter in "$root"/services/edge-api/internal/adapter/*/; do
  name=$(basename "$adapter")
  if ! grep -q "adapter-$name:" "$root/services/edge-api/.golangci.yml" ||
    [[ ! -f $root/services/edge-api/testdata/boundaries/internal/adapter/$name/wrong/wrong.go ]]; then
    echo "internal/adapter/$name needs a depguard rule and a fixture in testdata/boundaries." >&2
    exit 1
  fi
done

copies=$(mktemp -d "$root/tmp/boundaries.XXXXXX")
trap 'rm -rf "$copies"' EXIT

# refuses <name of the copy>: reads "rule file" lines, and expects the linter to refuse each file of the fixtures.
refuses() {
  local output rule file
  if output=$(golangci "${copies#"$root"/}" "${copies#"$root"/}/$1" 2>&1); then
    echo "The linter passed code with wrong imports in $1." >&2
    exit 1
  fi
  while read -r rule file; do
    if ! grep -q "$file.*not allowed from list '$rule'" <<<"$output"; then
      printf "Rule '%s' did not refuse %s. The linter said:\n%s\n" "$rule" "$file" "$output" >&2
      exit 1
    fi
  done
}

# From a copy, libs/go is three folders up.
mkdir "$copies/edge-api"
(
  cd "$root/services/edge-api"
  cp -R go.mod go.sum .golangci.yml cmd internal "$copies/edge-api/"
  cp -R testdata/boundaries/. "$copies/edge-api/"
  cd "$copies/edge-api"
  go mod edit -replace=github.com/icrona/atlas/libs/go=../../../libs/go
)
refuses edge-api <<'RULES'
domain internal/domain/wrong/wrong.go
app internal/app/wrong/wrong.go
app internal/app/wrong/transport.go
app internal/app/wrong/library.go
adapter-http internal/adapter/http/wrong/wrong.go
adapter-grpc internal/adapter/grpc/wrong/wrong.go
adapter-kms internal/adapter/kms/wrong/wrong.go
adapter-postgres internal/adapter/postgres/wrong/wrong.go
adapter-secrets internal/adapter/secrets/wrong/wrong.go
adapter-telemetry internal/adapter/telemetry/wrong/wrong.go
RULES

# The library's fixtures import a service that is not in its module, so a stub stands for it.
mkdir "$copies/go" "$copies/stub"
(
  cd "$root/libs/go"
  cp -R go.mod go.sum .golangci.yml internaltoken tracing "$copies/go/"
  for package in internaltoken tracing; do
    cp -R "testdata/boundaries/$package/wrong" "$copies/go/$package/"
  done
  cp -R testdata/boundaries/stub/. "$copies/stub/"
  mv "$copies/stub/go.mod.txt" "$copies/stub/go.mod"
  cd "$copies/go"
  go mod edit -require=github.com/icrona/atlas/services/edge-api@v0.0.0 \
    -replace=github.com/icrona/atlas/services/edge-api=../stub
)
refuses go <<'RULES'
library internaltoken/wrong/wrong.go
library tracing/wrong/wrong.go
RULES

# bank-sim is a simple layered program, not a hexagon: api and delivery, then store, then bank.
mkdir "$copies/bank-sim"
(
  cd "$root/sim/bank-sim"
  cp -R go.mod go.sum .golangci.yml cmd internal "$copies/bank-sim/"
  cp -R testdata/boundaries/. "$copies/bank-sim/"
)
refuses bank-sim <<'RULES'
bank internal/bank/wrong/wrong.go
store internal/store/wrong/wrong.go
delivery internal/delivery/wrong/wrong.go
api internal/api/wrong/wrong.go
RULES
echo "The wrong imports were refused."
