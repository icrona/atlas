# Contracts

The single source for the shapes that cross a boundary. Clients and servers follow these files.

## Layout

| Path | What it holds |
|---|---|
| `proto/` | protobuf. Internal gRPC calls now, event schemas later. |
| `openapi/` | OpenAPI 3.1. The REST routes of `edge-api`. |
| `buf.yaml` | protobuf lint and breaking-change rules |
| `buf.gen.yaml` | protobuf code generation |
| `redocly.yaml` | OpenAPI lint rules |

## Rules

- Changes within a version only add: a new message, field, route or optional property.
- A breaking change needs a new version, published beside the old one. For protobuf that is a new package, such as
  `atlas.ledger.v2`. For REST it is a new path prefix.
- Never reuse a protobuf field number.
- Names follow the glossary in [the domain model](../docs/02-domain-model.md).
- Generated code is not committed.

## Checks

Docker must be running. The tools run from images pinned in [`versions.env`](../versions.env), with no network.

| Command | Does |
|---|---|
| `make lint-contracts` | Lint, then the breaking-change check |
| `make breaking` | Only the breaking-change check |
| `make breaking BASE=<commit or branch>` | The same, against another base |

- `buf` lints protobuf and finds its breaking changes. Redocly lints OpenAPI. `oasdiff` finds OpenAPI breaking changes.
- The base is `origin/main`, or `main` without a remote. The check compares with the point where the branch left it.
- A file with no earlier version at the base is not compared. The output says so.
- The OpenAPI check also fails on warnings. A new value in a response enum, such as a new error code, may be reported.
  If the change is meant to be additive, agree on it in the pull request before changing the check.

## Code generation

`make generate` generates nothing yet. Each generator arrives with the code that uses it:

| Code | Arrives with |
|---|---|
| Java | `services/ledger` |
| Go | `services/edge-api` |
| TypeScript | `web/` |
