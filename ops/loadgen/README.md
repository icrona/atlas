# loadgen

Posts journal entries to the ledger over gRPC, as `payments` would, and measures them
([the benchmark of milestone 2](../../docs/handover/M2.md#the-benchmark)). It signs its tokens with the development key
of `payments`, which the ledger accepts in the `local` and `ci` profiles only.

## Run it

```sh
make bench                                        # 1, 8 and 32 clients, 60 s each after 10 s of warm-up
make load                                         # 8 clients for 30 s
make load ARGS="--clients 32 --hot-share 0.5 --replay-share 0.05 --refusal-share 0.05"
```

- Both need a running stack (`make up-core` is enough). They do not start or stop it.
- `make bench` writes `tmp/bench-<time>.json`, then runs [the invariant checker](../invariant-checker/README.md) once.
  A violation stays in the rows, so one run after the three steps finds it.
- The posted money stays. `make smoke` and `make e2e` expect a zero bank balance: run `make down && make up` first.
- Ctrl-C stops new calls, waits for the calls in flight and prints the partial result.

Outside Compose: run `./generate.sh`, set `LOADGEN_LEDGER_ADDR` and `PAYMENTS_DEV_TOKEN_PRIVATE_KEY`, then
`go run ./cmd/loadgen` in this folder. The Compose ledger does not publish its gRPC port, so this is for another ledger.

## What it does

1. Opens the accounts: for each marketplace `MARKETPLACE_FEES` and `PAYOUTS_IN_TRANSIT`, for each seller
   `SELLER_PENDING` and `SELLER_AVAILABLE`. The keys do not change, so a second run uses the same accounts.
2. With `--hot-share` below 1, gives every seller pending and available money.
3. Runs a closed loop: each client posts, waits for the answer and posts again.

| Entry ([recipes](../../docs/02-domain-model.md#7-journal-entry-recipes)) | Bank account | When |
|---|---|---|
| `payin`, with a new bank reference | Yes | A share of `--hot-share`. The default of 1 means pay-ins only, as the brief says. |
| `payout-settle`, with a new bank reference | Yes | Half of that share, when a payout is reserved and `--hot-share` is below 1 |
| `release` | No | The rest |
| `payout-reserve` | No | The rest |

| Flag | Default (`bench`) | Is |
|---|---|---|
| `--clients` | `8` (`1,8,32`) | Concurrent clients. A list runs one step for each. |
| `--duration` | `30s` (`60s`) | Measured time of each step |
| `--warmup` | `5s` (`10s`) | Time before that, which is not measured |
| `--count` | `0` | Ends a step after this many measured operations |
| `--marketplaces`, `--sellers` | `4`, `25` | Accounts to spread over |
| `--hot-share` | `1` | Share of entries on `BANK_SAFEGUARDING` |
| `--replay-share` | `0` | Share of calls that send an answered request again |
| `--refusal-share` | `0` | Share of calls that must answer `INSUFFICIENT_FUNDS` |
| `--deadline` | `3s` | Deadline of each attempt |
| `--retries` | `1` | Extra attempts after `UNAVAILABLE`, with the same key |
| `--addr` | `LOADGEN_LEDGER_ADDR` | The ledger |
| `--json`, `--out` | | The JSON report on standard output, or also in a file |

## What it checks

- A posted entry has the key, kind, marketplace, references and postings that were asked for.
- A replay gets the same answer as the first call, id and times included.
- A deliberate overdraft is refused. No other entry is: the run spends only money it has put in itself.
- `UNAVAILABLE` is retried, as the [design](../../docs/03-architecture.md#73-calls-between-services) says.
  `RESOURCE_EXHAUSTED` is counted as shed and is not retried. Any other status is an error.
- A step in which nothing was posted is an error.
- **It does not check balances.** `payments` may not read them. Run `make invariants` after a run.
- It does not watch the trial balance. The ledger's own scheduler does.

| Exit code | Means |
|---|---|
| 0 | Every answer was right |
| 1 | At least one wrong answer or unexpected status |
| 2 | Nothing was measured: a usage, setup or connection error |

## What the numbers mean

- **Entries per second** counts posted entries, not calls: no replays, refusals or failures.
- **Latency** is of answered calls, from the first attempt to the answer, a retry and its wait included. Shed and
  failed calls are counted and have no latency.
- **Shed** calls are entries that were not posted. The ledger turns a call away when it waits 250 ms for a database
  connection. Read `shed` beside the rate and the percentiles, which do not include those calls.
- **Closed loop.** A slow ledger gets fewer calls, so slow periods are under-represented in the percentiles
  (coordinated omission). The figures hold for that number of clients. They do not say what a caller sees at 600
  entries a second arriving on their own.
- **Lock wait time** is an estimate from samples of `pg_stat_activity`, ten a second: a session seen waiting counts for
  the whole interval. It covers every lock wait of the ledger's database, the key's advisory lock included. It needs
  `LOADGEN_DB_URL` with a role that sees other sessions. In Compose that is the superuser, in a read-only session.
- **The machine** is the one you ran on. The tool and the ledger share it. A laptop in Docker is not the reference
  hardware: record the figures as measured, and do not claim the target from them.
- Compare runs with the same settings on an empty database: the journal grows with each run.

## Tests

`go test ./...` runs against an in-process fake ledger and needs no Docker.
