# Build from the repository root: docker build -f ops/loadgen/Dockerfile -t atlas/loadgen .
# buf for code generation. The same image as BUF_IMAGE in versions.env.
FROM bufbuild/buf:1.76.0@sha256:d81ef436d89faaffda2f5241ebccc9e4a5a9c3aed626a2dab1a54086b01487ed AS buf

FROM golang:1.27.5-alpine@sha256:8a75a689dd0c842764e6df05ff6d8a06fd2c2824f3668352f747bef28e6b39fa AS build
COPY --from=buf /usr/local/bin/buf /usr/local/bin/buf
# The layout of the repository, which generate.sh and buf.gen.yaml count on.
WORKDIR /src
# The module files first, so that a change to the code does not download the modules again.
COPY ops/loadgen/go.mod ops/loadgen/go.sum ops/loadgen/
RUN cd ops/loadgen && go mod download
COPY contracts/ contracts/
COPY ops/loadgen/ ops/loadgen/
RUN BUF_BIN=/usr/local/bin/buf ops/loadgen/generate.sh \
    && cd ops/loadgen \
    && CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /loadgen ./cmd/loadgen

# No shell and no package manager.
FROM gcr.io/distroless/static-debian13:nonroot@sha256:8ce6dd87e9823c5b48dcfb2c8604714ccb351ce59607327bcc4957448da279b5
COPY --from=build /loadgen /loadgen
USER 65532:65532
ENTRYPOINT ["/loadgen"]
