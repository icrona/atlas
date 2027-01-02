# Roadmap

> Status: milestones 1 and 2 are built. The later ones are not.

What is built in which order, and how do we know each step is finished?

Effort is in part-time weeks of the owner's time: writing briefs, reviewing pull requests and operating the result.
The coding agent's time is not the limit. The estimates are rough until milestone 1 calibrates them.

## Rules

- Every milestone ends with the system running end to end.
- Nothing is built before its brief exists in `docs/handover/`.
- Tests, telemetry, infrastructure as code and security basics are part of every milestone from the first, not a later
  phase.
- Each milestone has a definition of done.
- In each milestone the repository owner builds one or two issues by hand. They are labelled `owner-built` and reviewed
  like any other pull request.
- The cut line is in [the scope](01-scope.md#cut-line).

Each milestone lists its write-ups: deep dives (walkthroughs in `docs/deep-dives/`), game days (scripted failure
drills in `ops/`) and postmortems (in `docs/postmortems/`).

## Milestone 1: walking skeleton (about 2 weeks)

**Goal:** every layer exists, thinly.

**Built**

- Build setup for Java, Go and the console. One command starts everything. Compose profiles.
- Every service has readiness and liveness endpoints (can it serve, is it alive) and a graceful stop, and takes all
  configuration from the environment.
- Terraform creating its first resources on LocalStack.
- A spike (a short experiment) that repeats the [early check](spikes/0001-localstack-free-plan.md) through Terraform
  and in CI, and checks whether fixed KMS key material survives a restart.
- The contracts pipeline with one gRPC method and one REST endpoint.
- `edge-api` calls `ledger` to read the balance of an account that the ledger's first migration creates, stored in
  PostgreSQL.
- Milestone 1 has no login. Its one route is read-only and exists only in the local and CI profiles.
- A trace across Go, Java and PostgreSQL visible in Grafana.
- One console page and one Playwright test.
- The pull-request pipeline: path filtering inside the workflow and one required `gate` check.
- Architecture rules (ArchUnit and the Go import rule), switched on from the first commit.
- Code scanning, dependency updates and secret scanning switched on.
- Measured memory use against [the budget](05-operations-view.md#7-memory-budget).

**Definition of done**

- [ ] A fresh clone starts with one command and the page shows data.
- [ ] One trace spans the three layers.
- [ ] Every service answers its readiness and liveness endpoints, and finishes requests in flight when stopped.
- [ ] The pipeline is green in under ten minutes.
- [ ] The LocalStack spike result is written into [ADR-0013](adr/0013-cloud-edges-on-localstack-with-terraform.md).

**Write-ups:** none.

## Milestone 2: ledger core (about 1.5 weeks)

**Goal:** a ledger that is correct under concurrency, with measured performance.

**Built**

- Accounts, journal entries, the posting algorithm, idempotency and account limits.
- The ledger remembers refusals: the first answer for an idempotency key stays its answer, an entry or a refusal.
  The table `entry_answers` holds it.
- The journal is partitioned (split into parts) by month from the first migration. Two unpartitioned tables,
  `entry_answers` and `bank_movements`, keep keys and bank references unique.
- Insert-only privileges and row-level security.
- The outbox table and `EntryPosted` rows. Nothing publishes them until milestone 3.
- The trial balance, and a scheduler that checks every 60 seconds that it balances.
- Property-based tests, concurrency tests and the first version of the invariant checker.
- Mutation testing (checking that tests notice deliberate bugs) on the ledger domain.
- The hot-account benchmark, on one PostgreSQL server.

**Definition of done**

What proves each item: [the results](handover/M2-results.md#definition-of-done).

- [x] Promises I1 to I4 ([the promises](00-problem.md#the-promises)) hold under a concurrent load test. On a laptop in
      Docker, with 1, 8 and 32 clients.
- [x] A repeated key gets the same answer, including a refusal.
- [x] Entries are stored by month, and a key or bank reference stays unique across the months. A test covers the key.
      The bank reference rests on the primary key of an unpartitioned table, with no test over two months.
- [x] The trial-balance check reports no difference during the load test.
- [x] The benchmark numbers and the chosen hot-account strategy are written up, and ADR-0007 is amended. The target of
      300 entries a second is not shown to be met.
- [x] The mutation score meets the threshold set in this milestone's brief.

**Write-ups**

- Deep dive 1: hot accounts.
- Game day: break the lock order on a branch, cause a deadlock, diagnose it from the database and the dashboards.
- Postmortem of the game day.

## Milestone 3: payment flow (about 4.0 weeks)

**Goal:** money can be paid in, released, refunded and paid out, with a faulty bank.

It is built in two parts. Each ends with the system running.

### 3a: pay-in and release

**Built**

- The `payments` service: marketplace registration, seller onboarding, payments, bank credits, release and payment
  expiry.
- Suspense (money whose owner is not yet known) and its first exit: assign to a payment.
- `bank-sim` with virtual accounts and credit notifications, and with faults on them: duplicates, delays and reordering.
- Kafka, the outbox relay and the inbox.
- The public REST API with request signing and idempotency.
- Rate limits per marketplace.
- Internal tokens that carry the tenant and the actor. Every receiver verifies signature, issuer, audience and expiry.
- Leader locks (for jobs that only one instance, a running copy of a service, may run at a time) and shared work queues, so that
  [several instances can run](03-architecture.md#7-running-as-a-distributed-system).
- The rules for calls between services: deadline, one retry, load balancing and load shedding.
- [Trace ids end to end](05-operations-view.md#traces): returned to the caller, kept on records, and carried by work
  that happens later.
- The end-to-end suite in CI runs two instances of every Atlas service.
- Envelope encryption of account numbers, first used for the sender account on a bank credit.
- Console sign-in through Keycloak (the identity provider), with a second factor for every user
  ([ADR-0022](adr/0022-console-sign-in-with-a-second-factor.md)). Its users and rules are imported from a file in
  `infra/`, and the seed step creates the demo users.
- A check of two things about Keycloak: how much memory it uses, and that it supports PKCE (a safeguard for apps that
  cannot keep a secret) for the console.
- The five [console roles](01-scope.md#console-screens).
- Step-up: a sensitive action asks for a fresh sign-in.
- The operator host: the operator console and its API on their own host name.
- Binding staff to a marketplace (give a person a role in it), and API keys that a marketplace admin creates and
  revokes.
- Staff self-service: a marketplace admin binds and unbinds staff; an operator binds an admin only when there is none.
- The access log: the marketplace's own record of access changes, with its screen.
- Two console clients at the identity provider, one per console, each with its own audience (who a token is for).
- The [browser rules](adr/0018-console-as-a-react-single-page-app.md#browser-rules), each with a test.
- Suspending and resuming a marketplace.
- The onboarding checklist for each marketplace. Its webhook item can be met from milestone 4.
- The first screens: sellers, payments, API keys, team, access log, marketplaces and the attention queue.
- The audit trail.

**Definition of done**

- [ ] [J2](01-scope.md#in-version-1) and J3 pass end to end, and so does J1 without the payout bank account and the
  webhook endpoint.
- [ ] A bank notification delivered twice holds the money once.
- [ ] An unmatched credit can be assigned to a payment.
- [ ] A marketplace over its rate limit is refused.
- [ ] A call with a wrong or expired internal token is refused.
- [ ] Searching by a payment id returns the traces of its whole life, and its timeline links each step to its trace.
- [ ] The suite passes in CI with two instances of every Atlas service.
- [ ] When the instance that runs a leader job stops, another takes the job over.
- [ ] Console users sign in, and their actions appear in the audit trail.
- [ ] A console request without a second factor is refused.
- [ ] A sensitive action more than 5 minutes after sign-in asks for sign-in again, and then succeeds once.
- [ ] An operator's own session cannot create or read an API secret.
- [ ] A marketplace admin binds and unbinds staff, and cannot unbind the last admin.
- [ ] The access log shows each key and staff change, and each suspension, with who and when.
- [ ] A token from either console is refused on the other console's routes.
- [ ] Each browser rule has a passing test.
- [ ] Against Keycloak itself: a password-only sign-in gets no accepted token.
- [ ] Against Keycloak itself: a password-only re-login does not satisfy step-up.
- [ ] Against Keycloak itself: a user with no second factor enrolled cannot reach the console.
- [ ] If Keycloak cannot be made to hold the three rules above, the design says step-up is not a control.
- [ ] A suspended marketplace's commands are refused, and its incoming money is still recorded.

### 3b: money out

**Built**

- Refunds, including the return of an unmatched credit to its sender.
- Payouts and unknown outcomes.
- The suspense exit that assigns a credit to a seller, for a payout the bank sent back.
- Attention items for unknown outcomes, returned refunds and contradicted bank statuses. An operator can close an item
  with a reason.
- Timeouts and a circuit breaker on calls to the bank.
- `bank-sim` fault injection on transfers out, and the simulator panel, without statements.
- Payout destinations, stored with the same encryption.
- The payouts screen.

**Definition of done**

- [ ] J1 without the webhook endpoint, and J2 to J5, pass end to end.
- [ ] An unmatched credit can be returned to its sender, or assigned to a seller for a payout that came back.
- [ ] An unknown outcome and a contradicted bank status each raise an attention item.
- [ ] The invariant checker passes after runs with duplicates, delays, reordering and timeouts injected.
- [ ] No payout or refund is sent twice in those runs.

**Write-ups**

- Deep dive 2: exactly once with a bank that times out.
- Game day: the bank times out after paying; Kafka is stopped mid-flow.
- Postmortem of the game day.

## Milestone 4: webhooks and reconciliation (about 2.5 weeks)

**Goal:** marketplaces are told of changes, and every difference with the bank is named.

**Built**

- `webhook-dispatcher`, with secret rotation.
- A test event that a marketplace admin can send from the console to its own endpoint.
- The command log for `webhooks`, so a repeated command applies nothing.
- Operator list and delete of a marketplace's webhook endpoints, and the review list before a resume.
- The worked example of the [integration guide](integration-guide.md), run as an end-to-end test.
- The webhook address guard: it refuses URLs that lead to a non-public address.
- `recon` with the S3 to SQS path, statement signing, statement checks, matching and breaks.
- Statement production in `bank-sim` and in the simulator panel.
- The resolutions `INGEST`, `REVERSE` and `WRITE_OFF`.
- Unmatched debits.
- Every correction goes through `payments`; `recon` posts nothing.
- Every bank reference is evaluated again when an entry is posted for it or a statement that carries a line for it is
  matched.
- At most one open break per bank reference.
- The corrections:
  - late settle: the statement shows a debit for a returned payout or refund;
  - settle reversal: no statement shows the debit of a settled one;
  - credit restore: the statement shows a credit that was reversed;
  - offset: an unmatched credit is closed against an unmatched debit;
  - mark as not paid: an operator closes an instruction whose outcome stayed unknown.
- Attention items for unmatched debits, reversed holds, rejected statements and breaks.
- The marketplace webhooks screen.
- The operator screens for the ledger, reconciliation and the audit trail.
- End-to-end journeys J6 and J7.

**Definition of done**

- [ ] A statement with injected errors produces exactly the expected breaks.
- [ ] A statement with a missing or wrong signature is rejected.
- [ ] A statement that fails its own checks is rejected, and a corrected file for that date can be loaded.
- [ ] Each resolution and each correction leaves the invariants intact.
- [ ] A correction whose expected net no longer holds posts nothing, and the break opens again.
- [ ] Two `recon` instances never open two breaks for one bank reference.
- [ ] A repeated webhook command returns the stored result and applies nothing.
- [ ] A webhook URL that resolves to a private address is refused.
- [ ] An endpoint that is down for hours receives every event after it recovers. A repeat carries the same event id.
- [ ] One release produces one trace from `edge-api` to the first webhook attempt.
- [ ] After a secret rotation, deliveries can be verified with the old and the new secret for the overlap period.
- [ ] The audit trail screen shows who did what, and when.
- [ ] A test event reaches a registered endpoint, signed, and the onboarding checklist shows that it answered.
- [ ] The worked example of the integration guide passes as an end-to-end test.
- [ ] J1, now with the webhook endpoint, and J6 and J7 pass end to end.

**Write-ups**

- Deep dive 3: reconciliation.
- Game day: a statement with missing and mismatched lines.
- Postmortem of the game day.

## Milestone 5: reliability and scale-out (about 3 weeks)

**Goal:** the targets are measured, several instances run on Kubernetes, and failures can be handled.

**Built**

- Service-level objectives and burn-rate alerts. Complete dashboards.
- Load tests against the targets in [the scope](01-scope.md#targets).
- Performance write-ups with before and after numbers.
- Runbooks linked from alerts.
- Helm charts and [the reference topology](05-operations-view.md#8-reference-topology-on-kubernetes) on `kind`
  (Kubernetes in Docker), run nightly and on demand.
- Two PostgreSQL clusters and the Kafka cluster, each run by its Kubernetes operator (a controller that manages it).
- Health checks, graceful stop, rolling updates, disruption budgets (how many instances must stay up) and spread over
  nodes.
- Reading lists from standbys.
- Autoscaling of `edge-api`.
- The retention job that removes old operational rows.
- A spike that checks backups to LocalStack's object storage through the PostgreSQL operator.
- The hot-account benchmark with a synchronous standby (a commit waits until the copy has it).
- Drills: lose a database primary under load, lose a broker, lose a service instance in the middle of a saga (a
  multi-step operation), drain a node, roll every service under load.
- [Timeouts that bound a silent failure](03-architecture.md#7-running-as-a-distributed-system), and a drill that cuts
  an instance off mid-posting.
- The acknowledged-commands check: every command the load generator saw acknowledged is looked up after a failover.
- A checker that compares `payments` states with ledger entries, both ways.
- The rolling-update drill also tests saga recovery across two versions.
- Measure the unverified: a cancelled wait at `COMMIT`; how soon a client sees a new address; a lost primary node.
- The [failure behaviour table](05-operations-view.md#9-failure-behaviour) exercised, one row at a time.
- A backup (a base backup plus the archived write-ahead log) and a restore drill that follows
  [the order of work](05-operations-view.md#what-a-restore-loses-and-the-order-of-work): both clusters to one moment,
  topics recreated, kept outbox rows published again, saga steps finished under their original keys.
- Other restore steps: clear edge idempotency records, reset consumers, announce statements again, redo access changes.
- The remaining game days.

**Definition of done**

- [ ] Every target is met, or revised with a written reason. This includes the targets behind the next five lines.
- [ ] After a PostgreSQL primary's pod is killed, writes resume within 60 seconds.
- [ ] After each failover drill, every command acknowledged to the load generator still exists and has its entries.
- [ ] The time to resume writes after the loss of the primary's node is measured and reported.
- [ ] The loss of one instance of any service, or of one Kafka broker, fails no journey and causes no effect twice.
- [ ] A rolling update of every service under load fails no request at the edge, from a client that does not retry.
- [ ] The benchmark figures with and without a synchronous standby are written up.
- [ ] Each measurement marked unverified in the design has a written result.
- [ ] The cut-off drill frees the lost instance's locks, and the invariant checker passes.
- [ ] The backup spike result is written down in `docs/spikes/`.
- [ ] Every alert has a runbook.
- [ ] Each row of the failure behaviour table has been exercised and the result written down.
- [ ] The restore drill is timed and documented, and the invariant checker and a reconciliation pass after it.

**Write-ups**

- Deep dive 4: staying correct when a machine is lost.
- Game days and their postmortems.

## Milestone 6: security and release (about 1.5 weeks)

**Goal:** the controls are proven, and a release can be trusted.

**Built**

- A test or check for every row of the [threat model](06-threat-model.md).
- A test of every row of the [allow-list for internal calls](03-architecture.md#32-synchronous-calls).
- The Kubernetes network policy.
- The release pipeline with versioned images, a software bill of materials and provenance.
- One real schema change done with expand, migrate, contract, as a rolling update on `kind` under load.
- A pull request that breaks a contract, shown being rejected.

**Definition of done**

- [ ] Each threat-model row links to the test that verifies its control. A part marked "review only" says so.
- [ ] Every row of the allow-list has a test.
- [ ] A connection that the network policy does not allow is refused.
- [ ] A tagged release produces signed, attested images.
- [ ] The schema change completes with no failed request.
- [ ] The pull request that breaks a contract fails its checks.

**Write-ups**

- Deep dive on the schema change: what was deployed in which order, and why no request failed.

## Milestone 7: polish and version 1.0 (about 0.5 weeks)

**Goal:** a visitor understands the project in five minutes.

**Built**

- The top of the README as a five-minute path: one diagram, a two-minute recorded demo, one command, links to the
  four deep dives on the hard problems. A first version of this path, without the demo and the command, is there from
  Phase 0.
- The documentation site on GitHub Pages.
- A decision log.
- A page on how the coding agent was briefed, gated and reviewed.
- The 1.0.0 tag.

**Definition of done**

- [ ] The five-minute path works from a fresh clone.
- [ ] The documentation site is published.
- [ ] The 1.0.0 tag exists.

**Write-ups:** none.

## Summary

| Milestone | Effort estimate (part-time weeks) | Running total |
|---|---|---|
| 1. Walking skeleton | 2.0 | 2.0 |
| 2. Ledger core | 1.5 | 3.5 |
| 3. Payment flow | 4.0 | 7.5 |
| 4. Webhooks and reconciliation | 2.5 | 10.0 |
| 5. Reliability and scale-out | 3.0 | 13.0 |
| 6. Security and release | 1.5 | 14.5 |
| 7. Polish and version 1.0 | 0.5 | 15.0 |

After milestone 4 the system is a complete demonstration. Milestones 5 to 7 scale it out, harden it and release it.
