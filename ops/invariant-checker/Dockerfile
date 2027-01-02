# The build context is this folder: docker build -t atlas/invariant-checker ops/invariant-checker
FROM golang:1.27.5-alpine@sha256:8a75a689dd0c842764e6df05ff6d8a06fd2c2824f3668352f747bef28e6b39fa AS build
WORKDIR /src
# The module files first, so that a change to the code does not download the modules again.
COPY go.mod go.sum ./
RUN go mod download
COPY cmd/ cmd/
COPY internal/ internal/
# The folder of the state file. The final image has no shell to make it with.
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /invariant-checker ./cmd/invariant-checker && mkdir /state

# No shell and no package manager.
FROM gcr.io/distroless/static-debian13:nonroot@sha256:8ce6dd87e9823c5b48dcfb2c8604714ccb351ce59607327bcc4957448da279b5
COPY --from=build /invariant-checker /invariant-checker
# A new volume mounted here takes this owner.
COPY --from=build --chown=65532:65532 /state /state
USER 65532:65532
ENTRYPOINT ["/invariant-checker"]
