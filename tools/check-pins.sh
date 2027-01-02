#!/usr/bin/env bash
# "make pins": lists every pinned container image and download, with its tag, for a person to review. No network.
# Dependabot sees the Dockerfiles but not versions.env. The exit code is 1 when versions.env and a
# Dockerfile pin one image differently.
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
sed -nE 's/^ARG (OTEL_JAVA_AGENT_VERSION)=(.*)$/  services\/ledger\/Dockerfile  OpenTelemetry Java agent \2/p' \
  services/ledger/Dockerfile
grep -E '^[A-Z_]+_VERSION=' versions.env | sed 's/^/  versions.env  /'

# An image that versions.env and a Dockerfile both name must have the same pin in both.
drift=$(awk '{ name = $2; sub(/:[^:]*$/, "", name) }
  $1 == "versions.env" { env[name] = $2 "@" $3; next }
  (name in env) && env[name] != $2 "@" $3 { print name }' <<<"$pins")
if [[ -n $drift ]]; then
  echo >&2
  echo "versions.env and a Dockerfile pin this differently: $drift" >&2
  exit 1
fi
