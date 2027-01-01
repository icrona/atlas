# ADR-0008: Consistency without distributed transactions

- Status: Accepted
- Date: 2026-12-31

## Context

One instruction can touch several service databases, Kafka and a bank. No transaction covers them all. Requests and
messages can be repeated, and a process can die between any two steps. Each instruction must take effect once: promise
I5 ([the promises](../00-problem.md#the-promises)).

## Decision

There is no two-phase commit. Instead:
- Idempotent synchronous commands where an immediate yes or no is needed.
- A transactional outbox for facts: the event is stored with the state change and published afterwards, by one relay
  at a time per service so that order per key holds.
- Every `outbox` table has `seq`, from a database sequence, taken after the aggregate's row is locked in the same
  transaction. So `seq` follows commit order for one aggregate. The relay is a leader-only job: it selects unpublished
  rows in `seq` order, never "rows above a number it remembers". It marks a batch as taken and commits before it
  publishes.
- Every event carries `aggregate_version`, a counter on the aggregate's row that grows with each state change.
- Idempotent consumers with an inbox.
- Sagas (processes made of local transactions) orchestrated by Payments. A compensation is a new journal entry, never
  an undo.
- Before calling the ledger, a step claims its aggregate (marks it as taken by that step), so two different steps
  cannot both post for it.
- The first transaction of a command writes the aggregate together with its claim. So a crash at any point leaves a
  claim that can be seen.
- A claim holds what is needed to run the step again: the ledger key (`claim`), the whole posting request
  (`claim_request`) and the time (`claimed_at`). `claim_context` holds what the save step needs and the ledger does
  not: the target of the step, the command's scope, key and hash, and the trace context.
- `claim_request` is `bytea`: the exact bytes of the serialised message, stored with a hash version. Recovery sends
  those bytes unchanged, so a newer version of the code cannot build a different request for the same key. The
  rolling-update drill will test recovery across two versions.
- A claimed row changes only through its claim. A state change that posts no entry (`SUBMITTED`, `UNKNOWN`, back to
  `RESERVED`) is made only on a row with no claim. The scheduler skips a claimed row and tries later.
- A bank status that finds its instruction claimed is not acknowledged: `edge-api` answers 503 and the bank sends it
  again. So `BankStatusContradicted` is never lost.
- The state is saved after the ledger has answered. A step that is repeated gets the same answer for the same key: the
  same entry, or the same refusal. The exceptions are `NET_CHANGED` and `BANK_REFERENCE_ALREADY_RECORDED`, which are
  not stored as the key's answer ([ADR-0007](0007-double-entry-ledger-with-stored-balances.md)).
- The save is conditional on the claim alone. It changes the row only if the claim is still the one this step set. If
  not, another worker has finished the step: this one stops and reads again.
- If the ledger refuses the entry, the step saves the refused outcome (for a payout, `DECLINED`) under the same
  condition and clears the claim.
- A claim recovery scheduler runs a step again when its claim is older than 60 seconds. It conditions on the claim
  alone: the state cannot have moved under it. A claim older than 5 minutes raises an alert.
- If the ledger answers a saga step with `IDEMPOTENCY_CONFLICT` or `NET_CHANGED` where the flow does not expect it,
  that is a defect: the claim stays and its alert fires.
- Commands are idempotent (safe to repeat) in the services as well as at the edge. No command is taken to be safe by
  its nature.
  - A command that creates a row stores on it a scope (the marketplace id, or `platform:{operator subject}` for an operator's command),
    the idempotency key and the request hash, unique on scope and key. `api_keys` is unique on marketplace and key, and
    a repeat of "create an API key" returns the key without its secret.
  - A command that creates no row of its own writes a row to the service's `command_log` (scope, idempotency key,
    request hash, result, created at) **in the transaction that applies it**. A repeat returns the stored result and
    applies nothing. `payments`, `edge`, `webhooks` and `recon` each have the table.
  - In `payments`: `SetPayoutDestination`, `SetFeeRule`, release, assign, offset, mark as not paid, `ReverseBankMovement` and
    `WriteOffBankMovement`. In `edge`: suspend, resume, bind and unbind staff, revoke an API key, close an attention
    item. In `webhooks`: rotate a secret, delete an endpoint, send a test event, replay. In `recon`: resolve a break.
  - The request hash, at the edge and in every command row, covers the method, the path with query, and the body. The
    same key with a different hash is refused, also after the edge's record has expired.
  - A command-log row is kept 90 days. A repeat after that is a new command. This is a declared limit.
- A payout id and a refund id are name-based UUIDs (version 5) made from the scope and the idempotency key of the
  command that created them, with a separate namespace for each. Every other id is time-ordered. So a payout whose row
  was lost in a restore, and is asked for again with the same key, is the same instruction to the bank. Nothing relies
  on the order of ids.
- An operator's command carries the operator's `Idempotency-Key` through to `payments` and `recon`. At the edge, the
  scope of an idempotency record is the marketplace, or the operator for `/ops/v1` routes.
- `recon` claims a break too. A resolution first saves `RESOLVING`, which succeeds only if the break is `OPEN`, and then
  makes its call. A refusal puts the break back to `OPEN`. The exceptions are an `INGEST` whose rows are claimed (`BUSY`) and a
  `REVERSE` or `WRITE_OFF` answered `IN_PROGRESS`: the break stays `RESOLVING`. A recovery scheduler tries again, with the same keys, a break that
  stays `RESOLVING` for more than 60 seconds. After 5 minutes an alert fires. So two operators cannot both ask for a
  correction on one break.

The layers that make a repeat harmless are in [the system design](../04-system-design.md#2-exactly-once).

## Consequences

Better:
- Each service commits alone and stays available when others are slow.
- A crash is repaired by running the step again.

Costs:
- Eventual consistency is visible: a payment shows `HELD` a moment after the entry is posted.
- There are more states, and claims that the claim recovery scheduler must finish.
- Reconciliation jobs are needed.

## Alternatives considered

- **XA (two-phase commit) transactions.** Not chosen: Kafka, PostgreSQL and a bank cannot share one.
- **Writing to the database and the broker separately.** Not chosen: events are lost or invented.
- **Choreography only,** where services react to events with no coordinator. Not chosen: the payout process becomes
  hard to see and operate.
- **Change data capture for the outbox.** Good, but a heavy extra component. The polling relay can be swapped for it
  later.
