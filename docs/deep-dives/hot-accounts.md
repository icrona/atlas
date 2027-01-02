# Deep dive: the hot account

Every entry that moves money through the bank touches one ledger account, `BANK_SAFEGUARDING`. A posting locks that
account's row until it commits, so these entries run one at a time. How fast can they go, what sets the limit, and what
should Atlas do about it in milestone 2?

The short answer, on the machine used here:

- The row is held mostly for round trips and application work, not for the disk flush.
- A shorter hold raised the rate with 8 clients from 82 to between 133 and 136 entries a second, measured close together.
- The plain row lock stays. The target is not shown to be met.

Words such as **measured** and **inferred** are meant literally below.

## The setup and its limits

| Item | Value |
|---|---|
| CPU | Intel Core i7-8750H at 2.20 GHz, 6 cores, 12 threads (a laptop) |
| Docker | In a Colima virtual machine with 4 CPUs and 8 GB |
| `ledger` | One instance, memory limit 512 MB, no CPU limit, pool of 7 connections |
| PostgreSQL | 18.7, one server, no standby, memory limit 384 MB |
| PostgreSQL settings | `fsync = on`, `synchronous_commit = on`, `full_page_writes = on`, `wal_sync_method = fdatasync`, `commit_delay = 0`, `shared_buffers` 128 MB |
| Load | `ops/loadgen`, in the same virtual machine: pay-ins only, 4 marketplaces of 25 sellers, closed loop |

- This is not the reference hardware. No figure here is a claim about the target.
- The load is a closed loop: a client waits for an answer before it sends again. Under overload this sends fewer calls,
  so the percentiles understate what a caller would see at a fixed arrival rate.
- One server and no standby. A commit that waits for a standby costs more.
- The laptop lowers its CPU speed when it is warm. During the runs after the change it ran at 60 to 100 % of full speed,
  as `pmset -g therm` reports it. The same code gave different figures at different times of day. Compare runs made
  close together.
- Other containers were running on the machine, and were close to idle.

## The baseline

The code before the change. Each step ran 60 seconds after 10 seconds of warm-up
([data](data/baseline.json)). The invariant checker passed afterwards, on 32,518 entries.

| Clients | Entries/s | p50 ms | p99 ms | Shed | Lock wait ms/entry |
|---|---|---|---|---|---|
| 1 | 65.5 | 15.0 | 19.8 | 0 | 0.0 |
| 8 | 91.5 | 85.4 | 145.4 | 0 | 62.9 |
| 32 | 79.5 | 334.3 | 396.5 | 1229 | 71.5 |

The rule was twice the target, 600 entries a second, with the 99th percentile under 150 ms. The baseline misses it.

## Controls

Same code, same machine, 30 seconds each. The result tables are kept
([data](data/controls-before.txt)). The JSON of these runs was not kept.

| Control | 8 clients | 32 clients | What it says |
|---|---|---|---|
| No hot account (`--hot-share 0.0`) | 266.6/s, p99 72 ms | 197.3/s, p99 249 ms | The hot account costs about a factor of three. Without it, this machine is still far below 600/s, so no candidate for the hot account could reach the rule here. |
| A tenth of entries on it (`--hot-share 0.1`) | 208.7/s, p99 93 ms | Not run | The cost grows with the share of entries that queue. |
| `synchronous_commit = off`, pay-ins only | 92.0/s | 83.3/s | No change (1 client: 61.3/s). The wait for the disk flush is not what limits the rate. |

## One posting, before and after

One client, every statement logged by PostgreSQL (`log_min_duration_statement = 0`). `Server` is the time PostgreSQL
reports for the statement. `Gap` is the time from the end of the statement before to the start of this one: the network
and the application. Both are averages over the pay-in transactions of one run (783 before, 1,008 after). Logging slows
the run, so read the shape and not the third digit. One representative transaction of each run is kept:
[before](data/statement-log-before.txt), [after](data/statement-log-after.txt). The full logs were not kept.

PostgreSQL logs a statement as up to three steps: parse, bind and execute. `Server` adds their durations, and `Gap` is
the time before the first of them. The time between the steps of one statement is in neither column. So the rows add up
to less than the totals below the tables: after statement 3, to 9.7 of 10.8 ms before, and to 7.1 of 7.4 ms after.

**Before.** The row lock on `BANK_SAFEGUARDING` is taken by statement 3 and freed by the commit, statement 15.

| # | Statement | Round trip | Server ms | Gap ms |
|---|---|---|---|---|
| 1 | Advisory lock on the key | 1 | 0.09 | 0.18 |
| 2 | Look up the stored answer | 2 | 0.12 | 0.51 |
| 3 | Lock the accounts (`FOR UPDATE`) | 3 | 0.22 | 0.39 |
| 4 | Savepoint | 4 | 0.09 | 0.48 |
| 5 | Insert the bank reference row | 5 | 0.15 | 0.46 |
| 6 | Lock the bank reference row | 6 | 0.11 | 0.45 |
| 7 | Read the clock | 7 | 0.10 | 0.44 |
| 8 | Update two balances (one batch) | 8 | 0.53 | 0.75 |
| 9 | Insert the entry | 9 | 0.13 | 0.77 |
| 10 | Insert two postings (one batch) | 10 | 1.09 | 0.63 |
| 11 | Update the bank net | 11 | 0.14 | 0.50 |
| 12 | Insert the answer | 12 | 0.10 | 0.46 |
| 13 | Insert the outbox row | 13 | 0.11 | 0.52 |
| 14 | `SET LOCAL statement_timeout = 0` | 14 | 0.07 | 0.45 |
| 15 | `COMMIT` | 15 | 0.88 | 0.33 |

- The transaction took 12.5 ms. The accounts stayed locked for 10.8 ms after the locking statement ended.
- 12 round trips were made while they were locked.
- The server worked for 3.5 ms of that time. The rest was between statements.
- `BEGIN` is sent with the first statement, so it costs no round trip.

**After.**

| # | Statement | Round trip | Server ms | Gap ms |
|---|---|---|---|---|
| 1 | Advisory lock on the key | 1 | 0.11 | 0.22 |
| 2 | Look up the stored answer | 2 | 0.15 | 0.66 |
| 3 | Lock the accounts and read the clock | 3 | 0.31 | 0.71 |
| 4 | Savepoint, then add or lock the bank reference row | 4 | 0.32 | 0.56 |
| 5 | Write everything, in one statement | 5 | 1.49 | 2.34 |
| 6 | `SET LOCAL statement_timeout = 0` | 6 | 0.10 | 0.74 |
| 7 | `COMMIT` | 7 | 1.13 | 0.45 |

- The transaction took 9.8 ms. The accounts stayed locked for 7.4 ms after the locking statement ended.
- 4 round trips were made while they were locked.
- The gap before statement 5 is the largest. It is inferred to be the application building and rendering the one
  statement, and the event's bytes. It was not profiled.

## What changed

Three changes, each its own commit. No promise changed, and the lock order is the same: key, accounts in id order, bank
reference.

1. **The bank reference row in one round trip.** The savepoint goes with an `INSERT ... ON CONFLICT DO UPDATE ...
   RETURNING` that adds the row or locks the one there. It was an insert and then a `SELECT ... FOR UPDATE`.
2. **The clock is read by the statement that locks the accounts.** The locking query is a subquery, and the clock is
   read outside it. PostgreSQL does not merge a locking subquery into the query around it, so each row is read after
   its lock is granted. In the select list of the locking query itself, the clock would be read before the wait if the
   holder left the row unchanged. Only if the holder changed the row does PostgreSQL's re-check evaluate that list
   again, after the wait. A test pins this with a holder that only locks the row.
3. **One statement writes the entry.** Balances, entry, postings, bank net, answer and event are data-modifying common
   table expressions. It counts the balances and nets it changed, and the posting fails unless each was changed once.
   The tables appear in the order that making a month locks them.

What stays apart, and why:

| Round trip | Why it is separate |
|---|---|
| Lock the accounts | The decision needs the balances, and the application takes it. |
| Bank reference row | It is locked after the accounts. The application learns from the locked rows that the entry touches the bank. The net it returns is needed before anything is written. |
| The write | It needs the decision. |
| `SET LOCAL statement_timeout = 0` | It could be sent with the write. It is left to the transaction wrapper, which does it for every unit of work, so that no commit is ever cut short. |
| `COMMIT` | It must be seen to succeed on its own: an unclear end is an unknown outcome. |

- A test pins that a posting waiting for accounts holds no lock on the journal tables. Making a month locks accounts
  first, so the other order could deadlock with it.
- A journal entry now has at most 100 postings. All its writes are one statement, with a 5 s statement timeout, so a
  very large entry would be refused as busy on every retry.
- The refusal for lack of money still rolls the bank row back to the savepoint, and stores the answer.
- Validation and the reversed-entry lookup already ran before the account locks. Request hash, posting ids and event
  bytes are short CPU work. Some of it needs the entry id, which needs the lock. They were not moved.

### The effect of each change

Fresh stack for each run, 30 seconds after 30 seconds of warm-up, the four builds run in turn, twice
([log](data/per-change.txt)).

| Build | 1 client, entries/s | 8 clients, entries/s | 8 clients, p99 ms |
|---|---|---|---|
| Before | 51.8, 58.9 | 80.7, 72.6 | 152, 168 |
| + bank row in one round trip | 54.1, 59.9 | 92.7, 86.2 | 216, 237 |
| + clock with the lock | 63.1, 61.0 | 93.7, 89.6 | 563, 622 |
| + one statement writes the entry | 74.4, 76.1 | 124.5, 135.1 | 120, 110 |

- The first two changes alone made the slowest calls slower with 8 clients, in both rounds. The third removed it.
- The cause of that tail was not found. Inferred: a row that is updated very often does not serve its waiters in order
  in PostgreSQL, and a shorter hold changes who wins.

## After the change

`make bench` on a fresh stack for each run, made one after the other: the build with all three changes, then the code
before them, then the changed build again. The invariant checker passed after each.

| Run | Clients | Entries/s | p50 ms | p99 ms | Shed | Lock wait ms/entry |
|---|---|---|---|---|---|---|
| After, run 1 ([data](data/after-1.json)) | 1 | 67.9 | 14.5 | 19.2 | 0 | 0.0 |
| | 8 | 132.6 | 59.7 | 110.6 | 0 | 41.5 |
| | 32 | 143.9 | 220.3 | 299.3 | 3 | 38.0 |
| Before, same day ([data](data/before-same-day.json)) | 1 | 58.9 | 16.6 | 21.1 | 0 | 0.0 |
| | 8 | 81.6 | 96.4 | 156.9 | 0 | 69.9 |
| | 32 | 83.6 | 329.5 | 387.1 | 1000 | 67.6 |
| After, run 2 ([data](data/after-2.json)) | 1 | 76.5 | 12.7 | 16.6 | 0 | 0.0 |
| | 8 | 136.4 | 57.9 | 102.5 | 0 | 40.4 |
| | 32 | 138.8 | 227.7 | 305.4 | 3 | 39.2 |

- With 8 clients the 99th percentile is under 150 ms. With 32 clients it is about 300 ms.
- The two runs after the change differ by 13 % with one client and 3 % with eight. The laptop's speed is the likely
  reason (inferred).
- The rate is still less than a quarter of the 600 a second in the rule.

Controls on the changed build, 8 clients, 30 seconds after 10 seconds of warm-up:

| Control | Entries/s | p99 ms | Shed | Lock wait ms/entry |
|---|---|---|---|---|
| No hot account (`--hot-share 0.0`, [data](data/control-no-hot.json)) | 295.3 | 58.9 | 0 | 2.4 |
| A tenth of entries on it (`--hot-share 0.1`, [data](data/control-tenth-hot.json)) | 261.6 | 63.4 | 0 | 3.1 |

The hot account now costs a factor of about 2.2, where it cost about 3.

## Why the rate falls from 8 to 32 clients

- The ledger has 7 connections. With 8 clients or more, one posting runs and about 6 wait for the hot row. More clients
  cannot add work in the database.
- With 32 clients, the other 25 wait in the ledger for a connection. A call that waits 250 ms is turned away
  (`RESOURCE_EXHAUSTED`, counted as shed). The client sends the next one at once.
- So the latency at 32 clients is the wait for a connection, up to 250 ms, plus the wait for the row behind six others.
- A shorter hold keeps that wait under 250 ms. With 32 clients the run of the code before the change shed 1,000 calls,
  and the two runs after it shed 3 each.

The baseline posted less with 32 clients than with 8 (79.5 after 91.5). The shed calls are not shown to be the reason:

- The run of the code before the change on the same day shed 1,000 calls and posted no less: 83.6 after 81.6.
- After the change, with 32 clients run before 8, 32 clients posted 120.6 with 24 shed and 8 clients posted 148.5
  ([data](data/after-32-then-8.json)). With 8 run before 32, 32 was not lower.
- So a difference of this size between two steps moves with their order. Warm-up and the laptop's speed are the likely
  reason (inferred).
- The control with no hot account also fell, from 266.6 to 197.3, with no call shed. Its cause was not measured.

## The estimate and the measurement

The [design](../04-system-design.md#the-hot-account) estimated a commit of 2 to 5 ms, and so at most 200 to 500 entries
a second on one account.

- Measured: `COMMIT` took about 1 ms on the server, and turning the flush wait off changed nothing.
- Measured: the row was held for about 11 ms, most of it between statements.
- So on this machine the limit comes from round trips and application work while the lock is held, not from the flush.
- This says nothing about a server where the flush is slow, or where a commit waits for a standby.

## The decision

Keep candidate 1, the stored balance under a row lock, with the shorter hold. Candidate 2 is not built in this
milestone. The reasons, and how this differs from the milestone brief, are in the
[amendment to ADR-0007](../adr/0007-double-entry-ledger-with-stored-balances.md#amendment-milestone-2).

## What is not known

- The figures on the reference hardware.
- The cost of a synchronous standby: milestone 5.
- How much of the remaining hold is application time, and what it is spent on.
- Why the intermediate builds had a long tail.

## How to reproduce

```sh
make down && make up-core
make bench                                                              # 1, 8 and 32 clients, then the invariants
make down && make up-core
make load ARGS="--clients 8 --hot-share 0.0 --duration 30s --warmup 10s"  # a control
make down
```

The [load tool](../../ops/loadgen/README.md) explains the figures. `make bench` writes its report to `tmp/`. For the
statement log, set `log_min_duration_statement = 0` on the server for a short run with one client.
