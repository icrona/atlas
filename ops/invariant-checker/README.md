# invariant-checker

Recomputes the promises of [the problem](../../docs/00-problem.md#the-promises) from the rows of the ledger's database
([ADR-0017](../../docs/adr/0017-testing-strategy-and-the-invariant-checker.md)). It shares no code with the ledger, so
a bug there cannot hide the same bug here.

## Run it

```sh
make invariants              # against the running Compose stack
make invariants ARGS=--json
```

The CI job `smoke` runs it last, after a short load with 32 clients, so that it reads real entries.

Outside Compose, set `INVARIANT_CHECKER_DB_URL` and run `go run ./cmd/invariant-checker` in this folder.

| Flag | Does |
|---|---|
| `--json` | Writes the report as JSON. Logs always go to standard error. |
| `--check a,b` | Runs only these checks. May be repeated. |

| Exit code | Means |
|---|---|
| 0 | Every check passed, or was skipped |
| 1 | At least one check failed |
| 2 | Nothing was checked: a usage, connection or query error |

| Variable | Is |
|---|---|
| `INVARIANT_CHECKER_DB_URL` | The ledger database. Required. |
| `INVARIANT_CHECKER_DB_PASSWORD` | The password, when it is not in the URL |
| `INVARIANT_CHECKER_STATE_FILE` | Where `journal-history` keeps what it saw. Without it that check is skipped. |

## How it reads

- It connects as `ledger_checker` and refuses any other role. Row-level security hides rows from the others, and a check
  that sees no row passes.
- All checks run in one `READ ONLY` transaction at `REPEATABLE READ`, so they see one snapshot.
- The report says how many rows were read. Look at it: an empty database passes too.
- A result names at most 20 offending rows and counts all of them.

## Checks

| Check | Promise | Fails when |
|---|---|---|
| `entry-balance` | I1 | An entry's debits differ from its credits in a currency |
| `entry-postings` | I1 | An entry has fewer than two postings |
| `posting-currency` | I1 | A posting's currency is not its account's |
| `journal-history` | I2 | A row of a past month was changed, added or removed since the last run |
| `reversal-pointer` | I2 | A reversal points at no recording, or at one with another bank reference or marketplace, or one recording is reversed twice |
| `reversed-entry` | I2 | An entry that a reversal points at is not listed in `reversed_entries`, or a listed entry has no reversal |
| `account-balance` | I3 | A stored balance is not the sum of the account's postings, signed by its normal side |
| `account-limit` | I3 | An account that may not go below zero is below zero |
| `account-definition` | I3, I4 | An account's normal side or limit is not its type's |
| `books-balance` | I4 | `BANK_SAFEGUARDING` differs from the sum of all other accounts. This is also the trial balance. |
| `bank-movement` | I4 | A bank reference's net differs from its postings on `BANK_SAFEGUARDING` |
| `bank-recording` | I5 | A recording was posted while the net of its bank reference was not zero |
| `posting-marketplace` | structure | A posting's marketplace is not its entry's, or not its account's |
| `entry-answer` | structure | An entry has not exactly one answer with its key and hash, or an answer has no entry |
| `entry-outbox` | structure | An entry has not exactly one outbox row, or a payload cannot be read |
| `partition-month` | structure | An entry id is in a partition of another month |
| `account-last-entry` | structure | An account's `last_entry_id` is not the greatest entry id of its postings, or is set when it has none |

### `journal-history`

- It keeps a count and a hash of each partition of a closed month. A month is closed an hour after it ends.
- The first run records. Later runs compare. A failed run keeps the old record, so it fails again.
- With no earlier record of a closed month there is nothing to compare, and the check is skipped, not passed.
- It sees a change only between two runs. A change before the first run, or in the open month, is invisible to it.
- The state file belongs to one database. Remove it when the database is made anew. `make down` does that.

## What it cannot prove

| Promise | Why not |
|---|---|
| I5, each instruction takes effect once | It is about requests from outside. `bank-recording` covers one case: two live recordings of one bank reference. The rows do not show that two other entries were one instruction. |
| I6, rounding | The fee rule and the payment are in `payments`, which arrives in milestone 3. |
| I7, reconciliation | Statements and breaks are in `recon`. |
| I8, isolation | It is about requests, not stored rows. A test on every endpoint checks it. |

- A lost commit removes an entry with its postings and answer. What is left still balances.
- `entry-outbox` expects outbox rows to stay. A job that deletes published rows would need this check narrowed.

## Tests

`go test ./...` needs Docker. It starts PostgreSQL, runs the ledger's
[role script](../../services/ledger/db/init-roles.sh), applies the ledger's
[migrations](../../services/ledger/src/main/resources/db/migration/) in version order, and breaks one invariant at a
time. With Colima, set the [two variables](../../services/ledger/README.md#build-and-test) that say where Docker is.
