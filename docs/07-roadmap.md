# Roadmap

What is built in which order, and how do we know each step is finished? Effort is in part-time weeks. All efforts are
estimates.

## Rules

- Every milestone ends with the system running end to end.
- Nothing is built before its brief exists in `docs/handover/`.
- Tests, telemetry, infrastructure as code and security basics are part of every milestone from the first, not a later
  phase.
- Each milestone has a definition of done.
- The cut line is in [the scope](01-scope.md#cut-line).

## Learning material

Each milestone also produces learning material in this repository:

- A walkthrough in `docs/deep-dives/`, where marked.
- One or two issues labelled `your-turn`, which the repository owner implements and submits as a pull request.
- From milestone 2, a game day (a scripted failure drill in `ops/`) with a postmortem in `docs/postmortems/`.

## Milestone 1: walking skeleton (about 1.5 weeks)

**Goal:** every layer exists, thinly.

**Built**

- Build setup for Java, Go and the console. One command starts everything. Compose profiles.
- Terraform creating its first resources on LocalStack.
- A spike (a short experiment) that confirms the free plan covers S3, SQS with S3 notifications, KMS, Secrets Manager
  and DynamoDB.
- The contracts pipeline with one gRPC method and one REST endpoint.
- `edge-api` calls `ledger` to open an account and read its balance, stored in PostgreSQL.
- A trace across Go, Java and PostgreSQL visible in Grafana.
- One console page and one Playwright test.
- The pull-request pipeline with path filters.
- Architecture rules (ArchUnit and the Go import rule), switched on from the first commit.
- Code scanning, dependency updates and secret scanning on.
- Measured memory use against [the budget](05-operations-view.md#7-memory-budget).

**Definition of done**

- [ ] A fresh clone starts with one command and the page shows data.
- [ ] One trace spans the three layers.
- [ ] The pipeline is green in under ten minutes.
- [ ] The LocalStack spike result is written into [ADR-0013](adr/0013-cloud-edges-on-localstack-with-terraform.md).

**Learning material**

- `your-turn` ideas: add a `GetAccount` method end to end; add readiness checks with tests.

## Milestone 2: ledger core (about 1.5 weeks)

**Goal:** a ledger that is correct under concurrency, with measured performance.

**Built**

- Accounts, journal entries, the posting algorithm, idempotency and account limits.
- Insert-only privileges and row-level security.
- The outbox and `EntryPosted`. The trial balance.
- Property-based tests, concurrency tests and the first version of the invariant checker.
- Mutation testing (checking that tests notice deliberate bugs) on the ledger domain.
- The hot-account benchmark.

**Definition of done**

- [ ] I1 to I4 hold under a concurrent load test.
- [ ] The benchmark numbers and the chosen hot-account strategy are written up, and ADR-0007 is amended.
- [ ] The mutation score meets the threshold set in this milestone's brief.

**Learning material**

- Deep dive 1: hot accounts.
- Game day: break the lock order on a branch, cause a deadlock, diagnose it from the database and the dashboards.
- `your-turn` ideas: the reversal use case; an account statement query.

## Milestone 3: payment flow (about 2 weeks)

**Goal:** money can be paid in, released, refunded and paid out, with a faulty bank.

**Built**

- The `payments` service with payment, bank credit, release, refund and payout.
- `bank-sim` with fault injection.
- Kafka, the outbox relay and the inbox.
- The public REST API with request signing and idempotency.
- Seller onboarding. Encryption of payout destinations.
- Console screens for sellers, payments and payouts.
- End-to-end journeys J1 to J5.

**Definition of done**

- [ ] J1 to J5 pass end to end.
- [ ] The invariant checker passes after runs with duplicates, delays, reordering and timeouts injected.
- [ ] No payout is ever sent twice in those runs.

**Learning material**

- Deep dive 2: exactly once with a bank that times out.
- Game day: the bank times out after paying; Kafka is stopped mid-flow.
- `your-turn` ideas: the payment expiry job; a payout list with filters.

## Milestone 4: webhooks and reconciliation (about 1.5 weeks)

**Goal:** marketplaces are told of changes, and every difference with the bank is named.

**Built**

- `webhook-dispatcher`.
- `recon` with the S3 to SQS path, matching, breaks and resolutions.
- The operator console screens.
- End-to-end journeys J6 and J7.

**Definition of done**

- [ ] A statement with injected errors produces exactly the expected breaks.
- [ ] Each resolution leaves the invariants intact.
- [ ] An endpoint that is down for hours receives its events after it recovers, once each.

**Learning material**

- Deep dive 3: reconciliation.
- Game day: a statement with missing and mismatched lines.
- `your-turn` ideas: duplicate-line detection; webhook replay.

## Milestone 5: reliability (about 1 week)

**Goal:** the targets are measured, and failures can be handled.

**Built**

- Service-level objectives and burn-rate alerts. Complete dashboards.
- Load tests against the targets in [the scope](01-scope.md#targets).
- Performance write-ups with before and after numbers.
- Runbooks linked from alerts.
- A backup and restore drill.
- The remaining game days, with postmortems.

**Definition of done**

- [ ] Every target is met, or revised with a written reason.
- [ ] Every alert has a runbook.
- [ ] The restore drill is timed and documented.

**Learning material**

- Game days and postmortems.
- One or two `your-turn` issues, named in the milestone brief.

## Milestone 6: security, Kubernetes and release (about 1.5 weeks)

**Goal:** the controls are proven, and a release can be trusted.

**Built**

- A test or check for every row of the [threat model](06-threat-model.md).
- Console login.
- The server-side request forgery guard.
- Helm charts and a deployment to kind in CI.
- The release pipeline with versioned images, a software bill of materials and provenance.
- One real schema change done with expand, migrate, contract under load.
- A pull request that breaks a contract, shown being rejected.

**Definition of done**

- [ ] Each threat-model row links to the test that verifies its control.
- [ ] A tagged release produces signed, attested images.
- [ ] The schema change completes with no failed request.

**Learning material**

- A walkthrough of the schema change: what was deployed in which order, and why no request failed.
- One or two `your-turn` issues, named in the milestone brief.

## Milestone 7: polish and version 1.0 (about 0.5 weeks)

**Goal:** a visitor understands the project in five minutes.

**Built**

- The top of the README as a five-minute path: one diagram, a two-minute recorded demo, one command, links to the
  three deep dives.
- The documentation site on GitHub Pages.
- A decision log.
- A page on how the coding agent was briefed, gated and reviewed.
- The 1.0.0 tag.

**Definition of done**

- [ ] The five-minute path works from a fresh clone.
- [ ] The documentation site is published.
- [ ] The 1.0.0 tag exists.

**Learning material**

- None new. The repository owner walks the five-minute path as a first-time visitor and reports what is unclear.

## Summary

| Milestone | Effort estimate (part-time weeks) | Running total |
|---|---|---|
| 1. Walking skeleton | 1.5 | 1.5 |
| 2. Ledger core | 1.5 | 3.0 |
| 3. Payment flow | 2.0 | 5.0 |
| 4. Webhooks and reconciliation | 1.5 | 6.5 |
| 5. Reliability | 1.0 | 7.5 |
| 6. Security, Kubernetes and release | 1.5 | 9.0 |
| 7. Polish and version 1.0 | 0.5 | 9.5 |
