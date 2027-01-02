#!/bin/sh
# Writes the ledger's Go client of the load tool from contracts/. The code is not committed.
# Usage: ops/loadgen/generate.sh
# As tools/generate-go.sh: buf runs from the image pinned in versions.env, with no network. The image build has no
# Docker, so it sets BUF_BIN to a buf binary copied from the same image.
set -eu

module=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$module/../.." && pwd)

rm -rf "$module/internal/gen"
mkdir -p "$module/internal/gen" "$module/bin/plugins"

# The protobuf plugins, at the versions in go.mod. For the image they must be Linux binaries.
if [ -z "${BUF_BIN:-}" ]; then
  arch=$(docker version --format '{{.Server.Arch}}')
  set -- env GOOS=linux GOARCH="$arch" CGO_ENABLED=0
else
  set -- env CGO_ENABLED=0
fi
(
  cd "$module"
  "$@" go build -o bin/plugins/protoc-gen-go google.golang.org/protobuf/cmd/protoc-gen-go
  "$@" go build -o bin/plugins/protoc-gen-go-grpc google.golang.org/grpc/cmd/protoc-gen-go-grpc
)

if [ -z "${BUF_BIN:-}" ]; then
  # shellcheck source=/dev/null
  . "$root/versions.env"
  docker run --rm --network none --user "$(id -u):$(id -g)" --env HOME=/tmp \
    --env PATH=/work/ops/loadgen/bin/plugins:/usr/local/bin:/usr/bin:/bin \
    --volume "$root:/work" --workdir /work/contracts \
    "$BUF_IMAGE" generate --template ../ops/loadgen/buf.gen.yaml
else
  # The image keeps the repository's layout, so the paths of the template hold.
  (cd "$root/contracts" && PATH="$module/bin/plugins:$PATH" "$BUF_BIN" generate --template "$module/buf.gen.yaml")
fi
