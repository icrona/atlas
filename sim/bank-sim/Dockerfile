# The build context is this folder: docker build -t atlas/bank-sim sim/bank-sim
FROM golang:1.27.5-alpine@sha256:8a75a689dd0c842764e6df05ff6d8a06fd2c2824f3668352f747bef28e6b39fa AS build
WORKDIR /src
# The module files first, so that a change to the code does not download the modules again.
COPY go.mod go.sum ./
RUN go mod download
COPY cmd/ cmd/
COPY internal/ internal/
# The folder of the database. The final image has no shell to make it with.
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /bank-sim ./cmd/bank-sim && mkdir /data

# No shell and no package manager. The health check is "bank-sim healthcheck".
FROM gcr.io/distroless/static-debian13:nonroot@sha256:8ce6dd87e9823c5b48dcfb2c8604714ccb351ce59607327bcc4957448da279b5
COPY --from=build /bank-sim /bank-sim
# A new volume mounted here takes this owner.
COPY --from=build --chown=65532:65532 /data /data
USER 65532:65532
EXPOSE 8080
ENTRYPOINT ["/bank-sim"]
