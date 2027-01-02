#!/usr/bin/env bash
# "make pins": lists every pinned container image and download, with its tag, for a person to review. No network.
# Dependabot sees the Dockerfiles but not versions.env. The exit code is 1 when versions.env and a
# Dockerfile pin one image differently, or when the Node, Go or JDK version is not the same everywhere.
set -euo pipefail

cd "$(dirname "$0")/.."

list() {
  sed -nE 's/^[A-Z_]+_IMAGE=([^@]+)@sha256:([0-9a-f]+)$/versions.env \1 \2/p' versions.env
  local file
  git ls-files '*Dockerfile' | while IFS= read -r file; do
    sed -nE "s|^FROM ([^ @\$]+)@sha256:([0-9a-f]+).*$|$file \1 \2|p" "$file"
  done
}

pins=$(list)
printf '%-32s %-60s %s\n' WHERE IMAGE:TAG DIGEST
while read -r where image digest; do
  printf '%-32s %-60s %.12s\n' "$where" "$image" "$digest"
done <<<"$pins"

echo
echo "Other downloads:"
for dockerfile in services/ledger/Dockerfile services/payments/Dockerfile; do
  sed -nE "s|^ARG (OTEL_JAVA_AGENT_VERSION)=(.*)$|  $dockerfile  OpenTelemetry Java agent \2|p" "$dockerfile"
done
grep -E '^[A-Z_]+_VERSION=' versions.env | sed 's/^/  versions.env  /'

failed=0

# An image that versions.env and a Dockerfile both name must have the same pin in both.
drift=$(awk '{ name = $2; sub(/:[^:]*$/, "", name) }
  $1 == "versions.env" { env[name] = $2 "@" $3; next }
  (name in env) && env[name] != $2 "@" $3 { print name }' <<<"$pins")
if [[ -n $drift ]]; then
  echo >&2
  echo "versions.env and a Dockerfile pin this differently: $drift" >&2
  failed=1
fi

# same <name in versions.env> <file> <sed expression that prints the version written there>
# A file in which nothing is found fails too, so that a changed format does not pass unnoticed.
same() {
  local wanted found
  wanted=$(sed -n "s/^$1=//p" versions.env)
  found=$(sed -nE "$3" "$2")
  # Every line found must be the wanted version.
  if [[ -z $wanted || -z $found ]] || grep -qvxF -- "$wanted" <<<"$found"; then
    echo "$2 has '${found//$'\n'/ }' where versions.env has $1=$wanted" >&2
    failed=1
  fi
}

same NODE_VERSION web/.nvmrc 'p'
same NODE_VERSION e2e/.nvmrc 'p'
same NODE_VERSION web/Dockerfile 's/^FROM node:([0-9.]+)[-@].*/\1/p'
same GO_VERSION libs/go/go.mod 's/^go ([0-9.]+)$/\1/p'
same GO_VERSION services/edge-api/go.mod 's/^go ([0-9.]+)$/\1/p'
same GO_VERSION services/edge-api/Dockerfile 's/^FROM golang:([0-9.]+)[-@].*/\1/p'
same GO_VERSION ops/invariant-checker/go.mod 's/^go ([0-9.]+)$/\1/p'
same GO_VERSION ops/invariant-checker/Dockerfile 's/^FROM golang:([0-9.]+)[-@].*/\1/p'
same GO_VERSION ops/loadgen/go.mod 's/^go ([0-9.]+)$/\1/p'
same GO_VERSION ops/loadgen/Dockerfile 's/^FROM golang:([0-9.]+)[-@].*/\1/p'
same GO_VERSION sim/bank-sim/go.mod 's/^go ([0-9.]+)$/\1/p'
same GO_VERSION sim/bank-sim/Dockerfile 's/^FROM golang:([0-9.]+)[-@].*/\1/p'
# The Java images are tagged with the full release; versions.env names the major version.
same JDK_VERSION services/ledger/Dockerfile 's/^FROM eclipse-temurin:([0-9]+)[._-].*/\1/p'
same JDK_VERSION services/ledger/build.gradle.kts 's/.*JavaLanguageVersion\.of\(([0-9]+)\).*/\1/p'
same JDK_VERSION services/payments/Dockerfile 's/^FROM eclipse-temurin:([0-9]+)[._-].*/\1/p'
same JDK_VERSION services/payments/build.gradle.kts 's/.*JavaLanguageVersion\.of\(([0-9]+)\).*/\1/p'
same JDK_VERSION libs/java/build.gradle.kts 's/.*JavaLanguageVersion\.of\(([0-9]+)\).*/\1/p'

exit "$failed"
