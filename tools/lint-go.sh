#!/usr/bin/env bash
# Format, vet, lint and import-boundary checks for the Go modules. Needs Docker and the generated code.
# Usage: tools/lint-go.sh
set -euo pipefail

root=$(git rev-parse --show-toplevel)
# shellcheck source=/dev/null
. "$root/versions.env"
checker=$root/ops/invariant-checker
module=$root/services/edge-api
loadgen=$root/ops/loadgen
banksim=$root/sim/bank-sim

# Format and vet, then fetch the modules: the linter runs with no network.
prepare() {
  cd "$1"
  echo "gofmt and go vet: ${1#"$root"/}"
  local unformatted
  unformatted=$(gofmt -l .)
  if [[ -n $unformatted ]]; then
    printf 'Not formatted with gofmt:\n%s\n' "$unformatted" >&2
    exit 1
  fi
  go vet ./...
  go mod download
}

prepare "$checker"
prepare "$loadgen"
prepare "$banksim"
prepare "$module"

modcache=$(go env GOMODCACHE)
mkdir -p "$root/tmp/golangci"

golangci() {
  docker run --rm --network none --user "$(id -u):$(id -g)" --env HOME=/tmp \
    --env GOTOOLCHAIN=local --env GOPROXY=off --env GOFLAGS=-buildvcs=false \
    --env GOMODCACHE=/modcache --env GOCACHE=/cache/go --env GOLANGCI_LINT_CACHE=/cache/lint \
    --volume "$modcache:/modcache:ro" --volume "$root/tmp/golangci:/cache" \
    --volume "$1:/work:ro" --workdir /work \
    "$GOLANGCI_LINT_IMAGE" golangci-lint run ./...
}

echo "golangci-lint"
golangci "$checker"
golangci "$loadgen"
golangci "$banksim"
golangci "$module"

# The proof that the boundary rule fails: a copy of the module with a wrong import in each layer must not pass.
echo "import-boundary proof"
for adapter in internal/adapter/*/; do
  name=$(basename "$adapter")
  if ! grep -q "adapter-$name:" .golangci.yml || [[ ! -f testdata/boundaries/internal/adapter/$name/wrong/wrong.go ]]; then
    echo "internal/adapter/$name needs a depguard rule and a fixture in testdata/boundaries." >&2
    exit 1
  fi
done

copies=$(mktemp -d "$root/tmp/boundaries.XXXXXX")
trap 'rm -rf "$copies"' EXIT

# refuses <module>: reads "rule file" lines, and expects the linter to refuse each file of the module's fixtures.
refuses() {
  local copy output rule file
  copy=$copies/$(basename "$1")
  mkdir "$copy"
  (cd "$1" && cp -R go.mod go.sum .golangci.yml cmd internal "$copy/" && cp -R testdata/boundaries/. "$copy/")

  if output=$(golangci "$copy" 2>&1); then
    echo "The linter passed code with wrong imports in ${1#"$root"/}." >&2
    exit 1
  fi
  while read -r rule file; do
    if ! grep -q "$file.*not allowed from list '$rule'" <<<"$output"; then
      printf "Rule '%s' did not refuse %s. The linter said:\n%s\n" "$rule" "$file" "$output" >&2
      exit 1
    fi
  done
}

refuses "$module" <<'RULES'
domain internal/domain/wrong/wrong.go
app internal/app/wrong/wrong.go
app internal/app/wrong/transport.go
adapter-http internal/adapter/http/wrong/wrong.go
adapter-grpc internal/adapter/grpc/wrong/wrong.go
adapter-telemetry internal/adapter/telemetry/wrong/wrong.go
RULES
# bank-sim is a simple layered program, not a hexagon: api and delivery, then store, then bank.
refuses "$banksim" <<'RULES'
bank internal/bank/wrong/wrong.go
store internal/store/wrong/wrong.go
delivery internal/delivery/wrong/wrong.go
api internal/api/wrong/wrong.go
RULES
echo "The wrong imports were refused."
