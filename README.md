# Atlas

A small, production-shaped payments platform with a double-entry ledger at its core: Java and Go services, a web
console, end-to-end tests, observability and infrastructure as code.

**Status:** Phase 0, design. There is no application code yet. The design is being written in [`docs/`](docs/).

## How this project is built

Atlas is written by Claude Code, Anthropic's coding agent, under the direction and review of the repository owner. The
owner chooses the problem, makes the design decisions, reviews every change and operates the result.

- Decisions are recorded as ADRs in `docs/adr/`.
- Each milestone is built from a written brief in `docs/handover/`.
- The rules the agent works under are in [`CLAUDE.md`](CLAUDE.md).

## Repository layout

| Path | What it holds |
|---|---|
| `services/` | Backend services, in Java and Go, one folder per bounded context |
| `web/` | The React console |
| `contracts/` | protobuf, OpenAPI and event schemas |
| `e2e/` | End-to-end tests |
| `infra/` | Docker Compose, Terraform, Helm and observability configuration |
| `ops/` | Runbooks, game-day scripts and load tests |
| `docs/` | Problem, scope, domain model, architecture, ADRs, deep dives and postmortems |

## Licence

[MIT](LICENSE)
