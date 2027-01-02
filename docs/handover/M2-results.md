# Milestone 2 results

What was built, what proves each [acceptance test of the brief](M2.md#acceptance-tests), and what does not yet.

- Date: 2027-01-02. The states are from runs on one machine: a laptop, an Intel Mac with Docker on Colima. Other work
  was running on it.
- This page does not read CI. "Where" names the CI job that is set up to run the check.

## What was built

| Pull request | What it brought |
|---|---|
| #22 | The gRPC methods and the `EntryPosted` event; the journal, answer, bank movement and outbox tables; four database roles, row-level security, monthly partitions |
| #23 | The domain: accounts, money, entries, kinds, the posting decision, the request hash; property tests; mutation testing with PIT |
| #24 | Opening accounts, posting in one transaction, the three queries, the concurrency and acceptance tests |
| #25 | The invariant checker |
| #27 | Internal tokens, the allow-list, signing in `edge-api`, its one retry and the retry budget |
| #28 | The load tool |
| #29 | The trial-balance job, the partition job and the leader lock |
| #30 | Mutation testing in CI |
| #31 | Entry ids on an account rise even when the database's clock steps back |
| #33 | A shorter hold on the hot account, at most 100 postings, the [deep dive](../deep-dives/hot-accounts.md) and the ADR-0007 amendment |

The wrap-up adds the [postmortem](../postmortems/2027-01-02-reversed-lock-order.md), this page and small fixes.

## Acceptance tests

| # | Test | What proves it | Where it runs | State |
|---|---|---|---|---|
| 1 | A posted entry moves the balances; `GetBalance` shows it | `PostingAcceptanceTest.acceptance01_aBalancedEntryMovesTheBalancesAndIsReturned` | Integration; CI job `java` | passes |
| 2 | A repeat returns the same entry; `confirmed_at` is set | `PostingAcceptanceTest.acceptance02_aRepeatReturnsTheSameEntryAndWritesConfirmedAt` | Integration; `java` | passes |
| 3 | Same key, another body: `IDEMPOTENCY_CONFLICT` | `PostingAcceptanceTest.acceptance03_theSameKeyWithAnotherBodyIsAConflict` | Integration; `java` | passes |
| 4 | An overdraft is refused, and stays refused | `PostingAcceptanceTest.acceptance04_anOverdraftIsRefusedAndStaysRefusedAfterMoneyArrives` | Integration; `java` | passes |
| 5 | A second recording for a bank reference is refused until the net is zero | `PostingAcceptanceTest.acceptance05_aSecondRecordingIsRefusedUntilACorrectionBringsTheNetToZero` | Integration; `java` | passes |
| 6 | A wrong expected net: `NET_CHANGED` | `PostingAcceptanceTest.acceptance06_aCorrectionWithAWrongExpectedNetIsRefused` | Integration; `java` | passes |
| 7 | 32 posters cannot overdraw an account | `PostingConcurrencyTest.acceptance07_concurrentPostersCannotOverdrawAnAccount` | Integration; `java` | passes |
| 8 | Runtime roles cannot update or delete a journal row | `PostingAcceptanceTest.acceptance08_theRuntimeRolesCannotUpdateOrDeleteAPostedJournalRow`; `JournalDatabaseIntegrationTest.theTenantRoleCannotInsertAJournalRow` | Integration; `java` | passes |
| 9 | A tenant unit of work cannot see another marketplace's rows | `JournalDatabaseIntegrationTest.theTenantRoleSeesItsMarketplaceOnlyAndNothingWithoutTheSetting`, `theTenantUnitOfWorkSeesItsMarketplaceOnlyAndLeavesNoSettingBehind`; `TokenAcceptanceTest.aTenantTokenSeesItsOwnMarketplaceOnly` | Integration; `java` | passes |
| 10 | No token, expired, wrong audience or not on the allow-list: refused | `TokenAcceptanceTest.aCallWithoutATokenIsRefusedByEveryMethod`, `anExpiredTokenIsRefused`, `theWrongAudienceIsRefused`, `edgeApiMayNotPostOrOpenAnAccount`, `paymentsMayNotQuery` | Integration; `java` | passes |
| 11 | A repeat in the next month returns the same entry | `PostingAcceptanceTest.acceptance11_aRepeatInTheNextMonthReturnsTheSameEntry` | Integration; `java` | passes |
| 12 | Trial balance zero during the 32-client run; the checker passes after it | `ScheduledJobsIntegrationTest.acceptance12_theTrialBalanceStaysAtZeroDuringThe32ClientRun` | Integration; `java` | **partly**, at the time: passes without the Go checker, and failed once under load. See [below](#test-12-and-the-invariant-checker) |
| 13 | Mutation score at or above 85 % | `make mutation` | CI workflow `mutation` | passes: 99.5 %. The build enforces the 85 % threshold. The report is an artifact of the `mutation` workflow |
| 14 | Every posting writes one outbox row with a `seq` and a trace context | `PostingAcceptanceTest.acceptance14_everyPostingWritesOneOutboxRowWithASeqAndATraceContext` | Integration; `java` | passes |
| 15 | `make up`, `smoke`, `trace-check`, `e2e` still pass | The [full local check](#the-full-local-check) | CI job `smoke` | **partly**, at the time: passes locally, `smoke` only on the second attempt |

## Test 12 and the invariant checker

What proves test 12 today:

- `ScheduledJobsIntegrationTest.acceptance12_theTrialBalanceStaysAtZeroDuringThe32ClientRun` keeps the trial balance
  at zero while 32 clients post 640 entries. It then recomputes the promises in Java, from the rows.
- `make bench` runs the Go checker once, after the steps with 1, 8 and 32 clients. In the
  [deep dive](../deep-dives/hot-accounts.md#after-the-change) it passed after the baseline, on 32,518 entries, and
  after each later run. With 32 clients the two runs of the final code posted 143.9 and 138.8 entries a second.
- At the time, the CI job `smoke` ran `make invariants` after `make smoke` and `make trace-check`. That CI run had no
  entries at all: it checked three empty accounts. The pull request that closes the gate's conditions makes the job run
  the checker last, after a load with 32 clients.

No automated test runs the Go checker after the 32-client Java test.

### Test 12 under load

- In a full `make test-java` run on a busy machine, test 12 failed once. Some of its samples of the trial-balance gauge
  were empty. Every value that was reported was 0.
- The ledger logged "The session of the leader locks is gone": the session did not pass its 2 s validity check. The
  instance dropped its lead, and a leader that loses its lead stops reporting the gauge, as designed.
- The test expects a value at every sample, so it fails when the lead is lost. Its class passed when run again.
- An earlier full run the same night failed elsewhere: a PostgreSQL test container did not become ready in time.
- Neither the code nor the test was changed for this at the time.
- Changed with the gate's conditions: the test waits for a first value before the load and accepts an empty sample. Every
  reported value must be 0, and one must be reported during the run. The log now tells a session that did not answer in
  2 s from one that is gone.

## Definition of done

The items of [the roadmap](../07-roadmap.md#milestone-2-ledger-core-about-15-weeks).

| Item | State | What proves it |
|---|---|---|
| I1 to I4 hold under a concurrent load test | Done for I1, I3 and I4. I2 rests on privileges (test 8); no closed month existed for the checker to compare | Tests 7 and 12; `PostingPropertiesTest`; the invariant checker passed after each benchmark run and after the game day's runs |
| A repeated key gets the same answer, including a refusal | Done | Tests 2, 3, 4; `PostingConcurrencyTest.manyCallsWithOneKeyMakeOneEntry` |
| Entries stored by month; a key or bank reference stays unique across months | Done | Test 11; `UniqueAcrossMonthsTest.aBankReferenceRecordedInOneMonthIsRefusedASecondRecordingInTheNextMonth` and `anIdempotencyKeyReplayedInTheNextMonthGetsTheFirstAnswerAndMakesNoSecondEntry` |
| The trial balance reports no difference during the load test | Done | Test 12; the gauge stayed 0 during the game day's runs |
| Benchmark and strategy written up; ADR-0007 amended | Done | [Deep dive](../deep-dives/hot-accounts.md); [amendment](../adr/0007-double-entry-ledger-with-stored-balances.md#amendment-milestone-2) |
| Mutation score meets the threshold | Done | Test 13 |

Write-ups: the deep dive, the game day and its [postmortem](../postmortems/2027-01-02-reversed-lock-order.md) are done.
The game day diagnosed the deadlock from PostgreSQL's log, the ledger's logs and a trace. There are no dashboards yet.

## Measured

| What | Figure |
|---|---|
| Benchmark, 8 clients, before and after the shorter hold | 81.6 entries a second, then 132.6 and 136.4; p99 157 ms, then 111 and 103 ms ([deep dive](../deep-dives/hot-accounts.md#after-the-change)) |
| Benchmark, 32 clients | 83.6, then 143.9 and 138.8; p99 387 ms, then 299 and 305 ms |
| Target of 300 entries a second | Not shown to be met |
| Brief's rule, 600 entries a second with p99 under 150 ms | **Missed.** Best with the brief's pay-ins: 148.5 a second (8 clients, p99 99 ms, run after the step with 32). With 32 clients: 143.9 a second, p99 299 ms ([deep dive](../deep-dives/hot-accounts.md#after-the-change)) |
| Mutation score | 99.5 %: 241 of 242 mutants. The one left is equivalent ([why](../../services/ledger/README.md#equivalent-mutants)) |
| Java tests, `make test-java` | 446 tests in `ledger`: 165 integration, 150 domain, 82 adapter, 23 configuration, 16 architecture, 10 application. On 2027-01-03 one failed in the full run and passed on a rerun of its class ([below](#test-12-under-load)) |
| Game day | 79 and 20 deadlocks in 60 s with the defect, none without ([postmortem](../postmortems/2027-01-02-reversed-lock-order.md#impact)) |

The machine is not the reference hardware. No figure here is a claim about the target.

## The full local check

Run on 2027-01-02 on `origin/main`'s code (commit `febcc87`), from an empty stack.

| Command | Result |
|---|---|
| `make up` | passed |
| `make smoke`, first attempt | **failed**: the first balance request answered 504 `DEADLINE_EXCEEDED` after 4 s |
| `make smoke`, second attempt on the same stack | passed |
| `make trace-check` | passed |
| `make e2e` | passed |
| `make invariants` | passed |
| `make down` | done |

- The stack started from empty and `make up` reported it healthy. `make smoke` then asked for the balance of the bank
  safeguarding account, its first request, and got 504 with code `DEADLINE_EXCEEDED`, "The request took too long."
  The same command on the same stack then passed.
- A cold ledger on a busy machine is the likely cause (inferred). It was not investigated further.
- Elsewhere on the same day, `make up` failed once on a download of the OpenTelemetry agent, and once because
  containers were not healthy in time while the load average was above 60. The agent's download is fixed here. The
  other is not.

## Defects found and fixed

| Defect | Fix | Pinned by | Pull request |
|---|---|---|---|
| A reversal could debit another marketplace: one marketplace could undo another's pay-in | A reversal must match the recording: same bank reference and marketplace | `aReversalCannotUndoAnotherMarketplacesPayIn` | #24 |
| `OpenAccount` could open a second `BANK_SAFEGUARDING` account | Platform accounts come from migrations only, and a unique index | `thereIsOnePlatformAccountOfEachType`, `noPlatformAccountCanBeOpened` | #24 |
| `ListEntries` paging could skip an entry that committed late | The entry id is made from the database's clock once the accounts are locked | `aReaderPagingByAccountWhileEntriesArePostedMissesNone` | #24 |
| The same, when the database's clock steps back | The id is kept above the last entry of every locked account | `aReaderPagingByAccountMissesNoneWhileTheClockStepsBack`, `EntryOrderIntegrationTest` | #31 |
| A call with no free connection waited | Turned away after 250 ms with `RESOURCE_EXHAUSTED` | `aCallThatFindsNoConnectionIsTurnedAwayAndTheInstanceStaysReady` | #24 |
| Making a month deadlocked with posting | Take the table locks in posting's order; wait at most 100 ms | `theJobMakesMonthsWhileEntriesArePostedWithoutADeadlock` | #29 |
| A malformed token could make the parser fail at run time | Every malformed token is refused the same way | `TokenInterceptorTest` | #27 |
| A committed development key was not refused outside `local` and `ci` | The start fails, also when two callers share a key | `CallerKeysTest` | #27 |
| Nothing pinned the lock order of tables in the single write statement | A test of what a waiting posting holds | `thePostingHoldsNoJournalTableWhileItWaitsForAccounts` | #33 |
| A very large entry was refused as busy on every retry | At most 100 postings | `anEntryWithTheMostPostingsIsPostedInsideTheStatementTimeout` | #33 |

### Fixed: a recording could be reversed twice

`payin`, `payin-reverse`, `credit-restore`, then a second `payin-reverse` of the first pay-in was accepted. The ledger
now refuses the last step (`ReversedOnceTest`).

Still to do: V9's backfill must run again in a later migration, after the old build is gone and before a product flow can
reach a reversal (milestone 4).

## Deviations from the brief

The brief was changed in the same pull requests where the code needed it. Against the brief as first written:

| Deviation | Why |
|---|---|
| Candidate 2 for the hot account was not built, though the baseline missed the rule | [The amendment](../adr/0007-double-entry-ledger-with-stored-balances.md#amendment-milestone-2) |
| `edge-api` retries once, and only within a budget; a quiet client may still retry three calls in ten seconds | So that retries cannot multiply load, and a quiet client is not left without one |
| At most 100 postings in an entry | One statement writes an entry under the account locks, with a 5 s limit |
| Token leeway is 5 s, not 30 s | Tokens live 60 s |
| A marketplace token reading another's account gets `NOT_FOUND`, not `PERMISSION_DENIED` | Row-level security does not reveal that the account exists |
| Platform accounts come from migrations only | See the defects above |
| The checker ran once after the three benchmark steps, not after each. | A violation stays in the rows, so one run after the steps finds it |
| `RESOURCE_EXHAUSTED`/`OVERLOADED` after 250 ms is not in the brief's error table. | A call that finds no connection is turned away, not queued |

## Not verified

- The benchmark on the reference hardware, and the target of 300 entries a second.
- A standby: the cost of a commit that waits for it, and what `COMMIT` answers when that wait is interrupted. There is
  no replication yet (milestone 5).
- More than one instance of `ledger` under load. The leader lock has tests, but the stack runs one instance.
- The Go invariant checker after the 32-client run of test 12, by an automated test. The two-instance end-to-end run of
  [milestone 3a-1](M3a-1.md) runs the checker last, and is meant to close this.
- The `RESOURCE_BUSY` detail code as a caller receives it under a real deadlock. The load tool does not print it.
- The nightly mutation run and its on-demand button were not checked from this machine.
- The cause of the slow first request after a start.
- `PostingLockTest` (most postings) once answered `ABORTED` under load. The test now sends such a call again and measures
  no time.
- The checker's output after the benchmarks was not kept.
- The full local check has not been repeated since #34.

## Open

- On milestone 2's code, `edge-api` turns `RESOURCE_EXHAUSTED` from the ledger into 500 `INTERNAL`. It should be 503
  `OVERLOADED`. Fixed in #34, the first slice of [M3a-1](M3a-1.md#how-the-work-lands).
- The Gradle distribution is downloaded during an image build with a 10 s connect timeout and no retry. It timed out
  in local builds.
- No deadlock counter or alert ([action items](../postmortems/2027-01-02-reversed-lock-order.md#action-items)).
- Open question, to settle before milestone 4: the recording of a restore can be reversed under a second key, although a
  reversal can happen once for a bank reference. The review's proposal: a reversal's key must equal
  `{kind}:{bank reference}`.

## Deliberately not in milestone 2

| Not there | Where it arrives |
|---|---|
| `payments`, Kafka, publishing the outbox, `ListAccounts` | Milestone 3a |
| A production key for `payments` | Milestone 3a |
| Replication, several instances, dashboards, alerts, load tests of the whole system | Milestone 5 |
| Balance snapshots, retention of old partitions | Not scheduled by the brief |

## What the next milestone inherits

From [M3a-1](M3a-1.md):

- Reused: the ledger's leader locks and scheduler, its token check and allow-list, the outbox table with one row per
  entry, the retry and its budget in `edge-api`, the `changes` and `gate` jobs.
- The ledger's contract only gains `ListAccounts`.
- The relay publishes `EntryPosted` as it is stored today. `ledger_platform` may not update the outbox yet; a migration
  grants it.
- The ledger has no limit on connection age and no cap on calls in flight. Slice 3 builds both.
- `tools/smoke.sh` and `e2e/tests/console.spec.ts` expect a zero bank balance. They must compare with the ledger once
  money moves.
