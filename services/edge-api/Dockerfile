# Build from the repository root: docker build -f services/edge-api/Dockerfile -t atlas/edge-api .
# buf for code generation. The same image as BUF_IMAGE in versions.env.
FROM bufbuild/buf:1.76.0@sha256:d81ef436d89faaffda2f5241ebccc9e4a5a9c3aed626a2dab1a54086b01487ed AS buf

# sqlc needs glibc, so it writes the code of the queries in its own image. The same image as SQLC_IMAGE.
FROM sqlc/sqlc:1.32.0@sha256:49581261b60f244c19f4f60396036fa3f488b6c859ef3a1c07015fe4f1b08ca0 AS queries
WORKDIR /src
COPY services/edge-api/sqlc.yaml ./
COPY services/edge-api/internal/adapter/postgres/ internal/adapter/postgres/
RUN ["/workspace/sqlc", "generate"]

FROM golang:1.27.5-alpine@sha256:8a75a689dd0c842764e6df05ff6d8a06fd2c2824f3668352f747bef28e6b39fa AS build
COPY --from=buf /usr/local/bin/buf /usr/local/bin/buf
WORKDIR /src
# The module files first, so that a change to the code does not download the modules again.
COPY libs/go/go.mod libs/go/go.sum libs/go/
COPY services/edge-api/go.mod services/edge-api/go.sum services/edge-api/
RUN cd services/edge-api && go mod download
COPY versions.env ./
COPY tools/generate-go.sh tools/
COPY contracts/ contracts/
COPY libs/go/ libs/go/
COPY services/edge-api/ services/edge-api/
RUN BUF_BIN=/usr/local/bin/buf tools/generate-go.sh
# After the script, which starts internal/gen anew.
COPY --from=queries /src/internal/gen/db/ services/edge-api/internal/gen/db/
RUN cd services/edge-api \
    && CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /edge-api ./cmd/edge-api

# No shell and no package manager. The health check is "edge-api healthcheck".
FROM gcr.io/distroless/static-debian13:nonroot@sha256:8ce6dd87e9823c5b48dcfb2c8604714ccb351ce59607327bcc4957448da279b5
COPY --from=build /edge-api /edge-api
USER 65532:65532
# The API and operations.
EXPOSE 8080 8082
ENTRYPOINT ["/edge-api"]
