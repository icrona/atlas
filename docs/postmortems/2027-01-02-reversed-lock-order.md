# Postmortem: deadlocks from a reversed lock order

- Date: 2027-01-02. All times are UTC.
- **This was a planned game day** ([milestone 2](../handover/M2.md#game-day)). The defect was made on purpose, on a
  branch that was never merged. No real system and no real money were involved.
- Evidence: [`data/2027-01-02-reversed-lock-order/`](data/2027-01-02-reversed-lock-order/).

## Summary

The ledger locks the accounts of an entry in ascending account id order
([how an entry is posted](../04-system-design.md#3-how-an-entry-is-posted)). On the game day, half the idempotency keys
locked them in descending order. Two postings could then each hold one account and wait for the other. PostgreSQL ended
one of them after a second.

Under load the ledger had deadlocks, turned callers away and lost most of its throughput. The books stayed right: a
deadlock rolls one whole transaction back.

The existing tests catch the defect. Today's telemetry shows that something is wrong, but nothing says "deadlock" and
nothing alerts.

## The defect

- Which keys are reversed is decided by a bit of the key's hash, so a retry takes the same order as the first call.
- `PostEntryService` passes the reversed list, and `JooqAccountRepository` orders the one locking statement by it.
- The first form of the defect did not run. The domain refuses accounts that do not arrive in ascending order, so every
  reversed call answered `INTERNAL`, and all 10 concurrency tests failed. The server's log already had deadlocks then.
- To show a real deadlock, the defect also had to sort the rows again before handing them to the domain. So the guard
  protects against a careless change, not against one that hides the order from it.

```mermaid
sequenceDiagram
    participant A as Transaction A (descending)
    participant S as Seller account row
    participant B as BANK_SAFEGUARDING row
    participant C as Transaction B (ascending)

    C->>B: lock, granted
    A->>S: lock, granted
    C->>S: lock, waits for A
    A->>B: lock, waits for B
    Note over A,C: Each holds what the other needs
    Note over A: After 1 s PostgreSQL's detector ends A
    A--xS: rollback, lock freed
    S-->>C: lock granted
    C->>C: posts and commits
```

PostgreSQL's log does not name the two rows. That they are the bank account and one seller account is inferred from the
load, which posts pay-ins only.

## Impact

Same machine, same flags, 8 clients, pay-ins only, 60 seconds each. The control is the code of `origin/main`.

| | Few sellers: 1 marketplace, 4 sellers | | Default: 4 marketplaces of 25 sellers | |
|---|---|---|---|---|
| | Defect | Control | Defect | Control |
| Entries posted | 170 | 2,594 | 1,492 | 3,272 |
| Entries per second | 2.8 | 43.2 | 24.8 | 54.4 |
| p99 latency of answered calls, ms | 2,636 | 513 | 1,470 | 514 |
| Failed calls | 116 | 0 | 36 | 0 |
| Shed calls (`RESOURCE_EXHAUSTED`) | 171 | 0 | 56 | 1 |
| Retried calls | 0 | 0 | 0 | 0 |
| Deadlocks (`pg_stat_database`, before and after) | 93 → 172 (79) | 0 → 0 | 175 → 195 (20) | 0 → 0 |
| Lock timeouts in PostgreSQL's log | 24 | 0 | 14 | 0 |
| Wrong answers | 0 | 0 | 0 | 0 |

Reports: defect [few](data/2027-01-02-reversed-lock-order/load-defect-few-sellers.json) and
[default](data/2027-01-02-reversed-lock-order/load-defect-default-sellers.json), control
[few](data/2027-01-02-reversed-lock-order/load-control-few-sellers.json) and
[default](data/2027-01-02-reversed-lock-order/load-control-default-sellers.json). Counters:
[defect](data/2027-01-02-reversed-lock-order/deadlocks-defect.txt),
[control](data/2027-01-02-reversed-lock-order/deadlocks-control.txt).

- Read the absolute figures with care. The machine was a laptop in Docker with other work running. The control posted
  far less than the 136 entries a second of [the deep dive](../deep-dives/hot-accounts.md). The load average was about
  13 to 14 during the defect runs and 7 to 8 during the control runs. The comparison shows the size of the effect, not
  a rate.
- The load is a closed loop, so the percentiles understate the wait.
- The control's warm-up had 5 lock timeouts. Its measured runs had none. So a lock timeout alone is not a sign of this
  defect on this machine.
- A first measured run of the defect is not used: its warm-up timed out and the ledger was cold.

### What the caller saw

- A victim gets gRPC `ABORTED` with the message "The ledger is busy, send the call again". The error table maps this to
  the detail code `RESOURCE_BUSY`. The load tool does not print detail codes, so that code was not observed on the wire.
- Other callers queued behind the deadlocked rows ran out of their 3-second deadline, or waited 250 ms for a database
  connection and were shed.
- Of the failed calls, the ledger logged 104 as given up in the database (79 deadlocks, 24 lock timeouts, 1 other) in
  the few-sellers run and 34 (20 and 14) in the default run. The other 12 and 2 are inferred to be deadlines that
  passed in the client.
- Retries hid nothing. The load tool retries `UNAVAILABLE` only, as the design says, and it retried 0 calls. A caller
  that repeats on `ABORTED` with the same key would hide most deadlocks from its own users.

### The money

- The trial-balance gauge `atlas_trial_balance_difference_minor` stayed 0.
- The invariant checker passed after the defect run, on 4,006 entries
  ([output](data/2027-01-02-reversed-lock-order/invariants-defect.txt)), and after the
  [control](data/2027-01-02-reversed-lock-order/invariants-control.txt).
- A deadlock rolled back one transaction as a whole. Nothing was stored for its key.

## Timeline

| Time | What happened |
|---|---|
| Before the runs | `PostingConcurrencyTest` run against the defect: 5 of 10 tests fail |
| 15:10:39 | Few-sellers run starts on a warm stack |
| 15:10:47 | First deadlock of that run in PostgreSQL's log |
| 15:11:00.939 | The deadlock shown below |
| 15:11:00.942 | The ledger logs its warning for the victim |
| 15:12:14 | Default-sellers run starts |
| 15:13:29 | It ends |
| 15:13:38 | The invariant checker passes |
| 15:18:50 | Control starts on a fresh stack with `origin/main`'s code |
| 15:21:28 | Control ends, with no deadlock |

## Detection

### In the tests

`PostingConcurrencyTest` asserts after every test that the server counted and logged no new deadlock. With the defect
5 of its 10 tests fail on that assertion. Two of them also give up with `ABORTED` after 20 tries.

| Test | Result with the defect |
|---|---|
| `entriesThatLockTwoAccountsInOppositeRequestOrderDoNotDeadlock` | Fails: `ABORTED`, and deadlocks |
| `acceptance07_concurrentPostersCannotOverdrawAnAccount` | Fails: `ABORTED`, and deadlocks |
| `aReaderPagingByAccountWhileEntriesArePostedMissesNone` | Fails: deadlocks |
| `aReaderPagingByAccountMissesNoneWhileTheClockStepsBack` | Fails: deadlocks |
| `concurrentRecordingsForOneBankReferenceAreAcceptedOnce` | Fails: deadlocks |
| The other five | Pass |

So the defect would not pass the `java` job of the pull-request workflow. That is inferred from the local run: the
branch is pushed for reference, but it has no pull request, so the workflow never ran on it. The class took about 15 minutes with the defect and 92 seconds without it.

The assertion matters. The posters in the tests retry, so without it three of the five would have passed.

### In production, with today's signals

No alert rule exists. Nobody would be told. The time to detect is however long it takes a caller to complain or a
person to look.

| Signal | Did it show the problem? |
|---|---|
| PostgreSQL's log | Yes, at once and by name. It is not collected: only the services send logs to Loki |
| `pg_stat_database.deadlocks` | Yes. It is not exported to Prometheus |
| Ledger log in Loki | A warning for each victim. Its message says "gave up waiting", as for a lock timeout. "deadlock detected" is only inside the stack trace |
| Traces in Tempo | The SQL span of a victim has status `ERROR` and the PostgreSQL message. The server span has no error status, only `rpc.grpc.status_code=10` |
| `rpc_server_duration_milliseconds_count` by status | `ABORTED`, `RESOURCE_EXHAUSTED` and `CANCELLED` rose ([figures](data/2027-01-02-reversed-lock-order/metrics-defect.txt), [control](data/2027-01-02-reversed-lock-order/metrics-control.txt)). It does not say why |
| Database pool metrics | No. The platform pool shows 7 used and 0 pending in both runs, although calls were shed |
| A deadlock metric | There is none |
| Trial balance and invariant checker | No, and rightly: the money was right |

PostgreSQL's log, one deadlock ([full excerpt](data/2027-01-02-reversed-lock-order/postgres-deadlock.txt)). The column
list of the statements is cut here:

```text
2027-01-02 15:11:00.939 UTC [546] ERROR:  deadlock detected
2027-01-02 15:11:00.939 UTC [546] DETAIL:  Process 546 waits for ShareLock on transaction 6425; blocked by process 554.
	Process 554 waits for ShareLock on transaction 6424; blocked by process 546.
	Process 546: select ... where "ledger"."accounts"."id" in (...) order by "ledger"."accounts"."id" desc for update) as "locked"
	Process 554: select ... where "ledger"."accounts"."id" in (...) order by "ledger"."accounts"."id" asc for update) as "locked"
2027-01-02 15:11:00.939 UTC [546] CONTEXT:  while locking updated version (0,72) of tuple in relation "accounts"
```

The same victim in the ledger's log ([excerpt](data/2027-01-02-reversed-lock-order/ledger-log.txt)) and in Tempo, trace
`e9c26e55fac4867b80859f0d6d4abf2d` ([spans](data/2027-01-02-reversed-lock-order/victim-trace.txt)):

| Span | Took | Status |
|---|---|---|
| `LedgerService/PostEntry` (server) | 1,067 ms | Unset, gRPC code 10 |
| The account lock (`SELECT ... FOR UPDATE`, descending) | 1,012 ms | `ERROR`: deadlock detected |

The 1,012 ms are mostly PostgreSQL's `deadlock_timeout` of 1 second, the wait before it looks for a cycle.

## Root cause

Two transactions took the same two row locks in opposite orders. The one rule that prevents it, one lock order for
every call, was broken for half the calls.

## The fix

**Do not merge the branch.** The rule stays as it is:

- Accounts are locked in ascending id order.
- The order is set in one place: `JooqAccountRepository.lock`, one statement with `ORDER BY id`.
- The domain refuses accounts that arrive in another order.
- `PostingConcurrencyTest` asserts zero deadlocks.

## What went well

- The tests fail on the defect, by name.
- A deadlock harmed no money and stored no half entry.
- The victim got a retryable status, not `INTERNAL`.
- PostgreSQL's log and the victim's trace show both the statement and the cause.

## What went badly

- Nothing alerts, and no metric counts deadlocks.
- The ledger's log message does not tell a deadlock from a lock timeout.
- A few deadlocks made many more calls fail: waiters ran out of time or were shed.
- The load tool shows neither counts by status nor detail codes. It keeps a few example messages.

## Action items

The owner milestone is a proposal. No brief holds these yet.

| Action | Milestone |
|---|---|
| A counter of deadlocks in `ledger` (SQLSTATE `40P01`), and an alert on any increase | 5 |
| Name the SQLSTATE in the ledger's "gave up waiting" log line | 5 |
| Collect PostgreSQL's log, or export `pg_stat_database.deadlocks` | 5 |
| Alert on `ABORTED` and `RESOURCE_EXHAUSTED` rates of the ledger | 5 |
| `payments` counts the ledger's `ABORTED` answers, so that claim recovery hides nothing | 3a |
| The load tool counts failures by status and prints the detail code | 5, with the load tests |

## Lessons

- One lock order is only as good as the test that counts deadlocks. Checking answers is not enough when callers retry.
- A guard on the order of a list does not prove the order of the locks.
- The loudest symptoms (timeouts, shed calls) were not the cause. The database said the cause first.
