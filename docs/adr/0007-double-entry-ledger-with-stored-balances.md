# ADR-0007: Double-entry ledger with stored balances

- Status: Accepted, amended in milestone 2 ([below](#amendment-milestone-2))
- Date: 2026-12-31

## Context

The ledger must keep four of [the promises](../00-problem.md#the-promises): entries balance (promise I1), history is
never rewritten (I2), a seller balance never goes below zero (I3) and the bank account equals what Atlas owes (I4).
Every movement through the bank touches one account, `BANK_SAFEGUARDING`.

## Decision

- A double-entry journal: every entry has debits equal to credits.
- The journal is append-only. The application's database role may only `INSERT` and `SELECT` on the journal tables.
  On `entry_answers` it may also `UPDATE` the one column `confirmed_at`
  ([what a commit guarantees](../03-architecture.md#74-what-a-commit-guarantees)).
- Balances are stored on account rows and updated in the same transaction as the entry, so I3 is checked at once.
- Accounts are locked in ascending account id order, so there are no deadlocks.
- Each entry has a unique idempotency key (a caller-chosen name for one instruction).
- The journal tables, `journal_entries` and `postings`, are partitioned (split into parts) by month from the first
  migration. The partition key is the entry id, which is time-ordered.
- A partitioned table cannot have a unique index without its partition key. So uniqueness lives in two small
  unpartitioned tables. `entry_answers` holds the idempotency key (its primary key), the request hash, and the entry id
  or the refusal. `bank_movements` holds the bank reference (its primary key) and the reference's **net**: the signed
  amount its entries have moved on `BANK_SAFEGUARDING`. It holds no entry id.
- A correction (`payin-reverse`, `settle-reverse`, `recon-writeoff`) carries the net it expects. The ledger posts it
  only if `bank_movements` holds exactly that net for the reference. Otherwise it refuses with `NET_CHANGED`.
- A stored answer for a key never changes. The first answer is an entry or a refusal, and it is returned again for
  ever. `entry_answers` holds it. A refusal for lack of funds is recorded there. So a declined payout stays declined,
  even if money arrives later: the marketplace sends a new payout.
- A refusal for lack of funds is the only refusal stored as the key's answer. No other refusal is stored.
  `NET_CHANGED` and `BANK_REFERENCE_ALREADY_RECORDED` depend on the bank reference's record, so the same key may be
  tried again once that record allows.
- Two-step movements use in-transit accounts.
- The hot-account strategy starts with the plain row lock. It is decided by measurement in milestone 2, and this ADR
  is amended then.

### The hot account

`BANK_SAFEGUARDING` is in every entry that moves money through the bank. A row lock is held until commit, so entries on
this account run one at a time. By estimate, not measurement, the plain design is close to its limit at the target of
300 entries per second ([targets](../01-scope.md#targets)). The estimate is set out in
[the system design](../04-system-design.md#3-how-an-entry-is-posted).

| Candidate | Write path | Read path | What it costs |
|---|---|---|---|
| 1. Baseline | Stored balance under a row lock, for every account | One row | Throughput is bound by commit time |
| 2. No stored balance for unchecked accounts | Postings on `BANK_SAFEGUARDING` are only inserted, so writes no longer queue | A snapshot plus the postings after it | A short range scan on reads, and a job that moves the snapshot forward |
| 3. Balance deltas | Each posting on the hot account appends a delta row | Stored balance, with deltas folded in by a job | As 2, with one more table |
| 4. Shards | Sixteen sub-accounts, picked by a hash of the entry id | Sum of sixteen rows | The lock model stays; contention drops with the number of shards |

Any candidate must keep these:
- I4 is computed from one consistent snapshot.
- Limits on seller accounts are still checked under their own row lock.
- `recon` is not affected, because it keeps its own table of bank postings.
- A balance snapshot may move only past postings that no open transaction can precede, or each folded posting is marked
  in the same transaction. Otherwise a posting that commits late is never counted.

The target of 300 entries per second is for one PostgreSQL server. Milestone 2 measures it there.

Replication raises the price of a commit. In the reference topology every commit also waits until a standby has it on
disk ([ADR-0019](0019-postgresql-replication-failover-and-scaling.md)). The hot-account ceiling is at most one divided
by the commit time: an upper bound, because the lock is also held for the statements before the commit. So the ceiling
drops. Milestone 5 measures and reports the replicated figure beside the first one. No target is claimed for it. If it
is far below the target, the choice in this ADR is opened again.

How the choice will be made, in milestone 2, on one PostgreSQL server:
- Run each candidate at 1, 8 and 32 concurrent clients on the reference hardware.
- Record entries per second, 99th percentile latency and lock wait time. Run the invariant checker after each run.
- Choose the simplest candidate that sustains twice the target with the 99th percentile under 150 ms. If the baseline
  does, keep the baseline.

## Amendment (milestone 2)

- Date: 2027-01-02
- Measurements: [hot accounts](../deep-dives/hot-accounts.md)

**Decision.** Keep candidate 1, the stored balance under a row lock, and hold the lock for less time. A posting now
makes four round trips to the database after the statement that locks the accounts, where it made twelve.

**This differs from the milestone brief**, which says: if the baseline misses twice the target, build candidate 2.
Candidate 2 is not built in this milestone, because:

1. The machine cannot judge the rule. Before the change, with no hot account at all, it posted about 267 entries a
   second with 8 clients. The rule asks for 600. A laptop result must not be used to claim or to refute it.
2. Holding the lock for less time is the simplest change, and its effect is measured.
3. Candidate 2 removes the row lock that orders entry ids on `BANK_SAFEGUARDING`. Paging by account without gaps relies
   on that order, and so does reconciliation, which reads that account. Candidate 2 first needs another ordering rule for
   that account.

**Not claimed.** The target of 300 entries a second is not shown to be met.

**Opened again** in milestone 5, with the benchmark on the reference topology with a standby.

## Consequences

Better:
- An overdraft is refused at the moment of posting.
- Reading a balance is one row.
- The books can be proved from the raw entries.

Costs:
- In the baseline, postings that share an account queue behind each other.
- A stored balance can, through a bug, disagree with the postings. The invariant checker recomputes it.
- Mistakes need a new entry that points at the old one.
- Uniqueness is checked in two extra tables, written in the same transaction as the entry.

## Alternatives considered

- **Summing postings on every read.** Not chosen: slow, and it cannot enforce I3 cheaply.
- **An event-sourced ledger with asynchronous balance projections.** Not chosen: balance checks become eventually
  consistent, so overdrafts are possible.
- **A single-entry transactions table.** Not chosen: it cannot prove I4.
- **Optimistic locking with retries.** Not the starting point: hot accounts cause retry storms. It is not one of the
  measured candidates.
