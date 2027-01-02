# Milestone 1 results

What proves each [acceptance test of the brief](M1.md#acceptance-tests), and what does not yet.

- Date: 2027-01-01. The states are from runs on one machine: an Intel Mac with Docker on Colima.
- This page does not read CI. "Where" names the CI job that is set up to run the check.

## Acceptance tests

| # | Test | What proves it | Where it runs | State |
|---|---|---|---|---|
| 1 | Fresh clone, `make up`, console shows `0.00 SGD` | `tools/up.sh` waits for every health check; `e2e/tests/console.spec.ts` reads the balance | Smoke; CI job `smoke`. A fresh clone was also run by hand, without a token | passes. The Collector has no Compose health check: `tools/up.sh` asks its health endpoint instead |
| 2 | Balance route answers 200 with `X-Trace-Id` | `make smoke`; `TestBalanceWithAnAmountOfZero`, `TestBalanceOverGRPC` | Unit, smoke; CI jobs `go`, `smoke` | passes except the `X-Trace-Id` part (owner-built issue) |
| 3 | Unknown id 404 with `code` and `trace_id`; malformed id 400 | `make smoke`; `TestErrorsAreProblemBodies`, `TestMalformedAccountIDIsRefusedWithoutCallingTheLedger` | Unit, smoke; CI jobs `go`, `smoke` | passes except the `X-Trace-Id` part (owner-built issue): `trace_id` is present and empty |
| 4 | `ledger` stopped: 503 or 504 within 4 s | `make smoke`; `TestAStoppedLedgerAnswers503WithinFourSeconds`, `TestASlowLedgerAnswers504WithinFourSeconds` | Integration, smoke; CI jobs `go`, `smoke` | passes |
| 5 | One trace, found by `X-Trace-Id`, with both services and the SQL query | `make trace-check` | Smoke; CI job `smoke` | passes except the `X-Trace-Id` part (owner-built issue): the trace is found by searching Tempo |
| 6 | PostgreSQL stopped: `/livez` 200 on both, `/readyz` 503 on `ledger` | `make smoke`; `HealthIntegrationTest.livezStaysUpAndReadyzFailsWhenTheDatabaseIsStopped` | Integration, smoke; CI jobs `java`, `smoke` | passes |
| 7 | A request in flight at the stop signal is answered | `GracefulStopIntegrationTest.aCallInFlightWhenTheServiceStopsStillGetsItsAnswer`; `TestARequestInFlightAtSIGTERMStillGetsItsAnswer` | Integration; CI jobs `java`, `go` | passes |
| 8 | No route outside `local` and `ci` | `TestDevRouteDoesNotExistOutsideLocalAndCI`, `TestOnlyLocalAndCIHaveDevRoutes` | Unit; CI job `go` | passes |
| 9 | A wrong import fails the build | Java: `ArchitectureRulesTest.aDomainClassThatImportsAnAdapterFailsTheRule`. Go: the import-boundary proof in `tools/lint-go.sh` | Unit and lint; CI jobs `java`, `go` | passes |
| 10 | The runtime role cannot create or alter a table | `LedgerIntegrationTest.theRuntimeRoleCannotChangeTheSchema` | Integration; CI job `java` | passes |
| 11 | A breaking contract change fails the check | `tools/contracts.sh breaking` (`make breaking`), shown with a deliberate break in a working copy | CI job `contracts` | passes. The showing in the pull request that added the check is not recorded in the repository |
| 12 | `validate` and policy scan pass; apply creates all; a second apply changes nothing | `make lint-terraform`; `make cloud-up` (applies, then plans again); `make spike` | CI jobs `terraform`, `terraform-apply` | passes locally. Apply is not run in CI yet: needs the LocalStack token as a secret |
| 13 | Playwright opens the page and reads the balance | `e2e/tests/console.spec.ts` (`make e2e`) | End to end; CI job `smoke` | passes |
| 14 | Pull-request workflow under ten minutes; documents-only passes `gate` alone | `tools/changed-areas.sh` chooses the jobs; `gate` in `pr.yml` | CI | to be read from CI by the lead. Locally, a documents-only change selects the `docs` area only |
| 15 | Idle memory written next to each estimate | [The memory budget](../05-operations-view.md#7-memory-budget) | Measured by hand | passes for what exists; other components are "not built yet" |

## The fresh clone

- Needed for `make up`, `make down`: Docker with the Compose plugin, `make`, `git`, `bash`, `curl`.
- `make smoke` and `make trace-check` also need Python 3. `make e2e` also needs Node and the Chromium download.
- No `.env`, no JDK, no Go, no Terraform.
- About 13 minutes to build the three Atlas images with no cache, then 40 seconds to 3 minutes for `make up`. The base images
  were already downloaded.
- With Colima, the clone must be under the home folder.

## Also set up in the wrap-up, not yet seen running

- Code scanning (`.github/workflows/codeql.yml`) and dependency updates (`.github/dependabot.yml`) first run on GitHub.
- The CodeQL actions are named by their major tag. They need a commit pin.

## Deliberately not in milestone 1

| Not there | Where it arrives |
|---|---|
| The `X-Trace-Id` response header, and `trace_id` in error bodies | Owner-built issue, this milestone |
| Posting, idempotency, journal tables, row-level security | Milestone 2 |
| Internal tokens, and the one retry of a call | Milestone 2 |
| Login and roles, the reverse proxy, the two console hosts | Milestone 3 |
| `payments`, `bank-sim`, Kafka, Keycloak, LocalStack in `core` | Milestone 3 |
| Webhooks, reconciliation, DynamoDB through Terraform | Milestone 4 |
| Dashboards, alerts, service-level objectives, load tests, Kubernetes | Milestone 5 |
| Image publishing, releases, software bill of materials | Milestone 6 |
| The documents site | Milestone 7 |
| The console's query library | With the second screen |
| The dependency review check and the nightly run of [the delivery pipeline](../05-operations-view.md#4-delivery-pipeline) | No milestone brief yet |
