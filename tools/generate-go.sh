#!/bin/sh
# Writes the Go code of edge-api from contracts/. The code is not committed.
# Usage: tools/generate-go.sh
# buf runs from the image pinned in versions.env, with no network. The image build has no Docker, so it sets
# BUF_BIN to a buf binary copied from the same image, and writes the code of the queries in a stage of its own.
set -eu

root=$(cd "$(dirname "$0")/.." && pwd)
module=$root/services/edge-api
# shellcheck source=/dev/null
. "$root/versions.env"

rm -rf "$module/internal/gen"
mkdir -p "$module/internal/gen/api" "$module/bin/plugins"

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
  docker run --rm --network none --user "$(id -u):$(id -g)" --env HOME=/tmp \
    --env PATH=/work/services/edge-api/bin/plugins:/usr/local/bin:/usr/bin:/bin \
    --volume "$root:/work" --workdir /work/contracts \
    "$BUF_IMAGE" generate
else
  (cd "$root/contracts" && PATH="$module/bin/plugins:$PATH" "$BUF_BIN" generate)
fi

# The queries of edge-api's database.
if [ -z "${BUF_BIN:-}" ]; then
  docker run --rm --network none --user "$(id -u):$(id -g)" --env HOME=/tmp \
    --volume "$root:/work" --workdir /work/services/edge-api \
    "$SQLC_IMAGE" generate
fi

(
  cd "$module"
  go run "github.com/oapi-codegen/oapi-codegen/v2/cmd/oapi-codegen@v$OAPI_CODEGEN_VERSION" \
    -config oapi-codegen.yaml "$root/contracts/openapi/edge-api.yaml"
)
