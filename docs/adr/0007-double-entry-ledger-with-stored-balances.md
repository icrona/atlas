# ADR-0007: Double-entry ledger with stored balances

- Status: Accepted (the hot-account strategy will be amended after milestone 2)
- Date: 2026-12-31

## Context

The ledger must balance (I1), never rewrite history (I2), never let a seller balance go below zero (I3) and prove that
the bank account equals what Atlas owes (I4). Every movement through the bank touches one account,
`BANK_SAFEGUARDING`.

## Decision

- A double-entry journal: every entry has debits equal to credits.
- The journal is append-only. The application's database role may only `INSERT` and `SELECT` on the journal tables.
- Balances are stored on account rows and updated in the same transaction as the entry, so I3 is checked at once.
- Accounts are locked in ascending account id order, so there are no deadlocks.
- Each entry has a unique idempotency key.
- Two-step movements use in-transit accounts.
- The hot-account strategy starts with the plain row lock. It is decided by measurement in milestone 2, against at
  least two alternatives, and this ADR is amended then.

## Consequences

Better:
- An overdraft is refused at the moment of posting.
- Reading a balance is one row.
- The books can be proved from the raw entries.

Costs:
- Postings that share an account queue behind each other.
- A stored balance can, through a bug, disagree with the postings. The invariant checker recomputes it.
- Mistakes need a new entry that points at the old one.

## Alternatives considered

- **Summing postings on every read.** Not chosen: slow, and it cannot enforce I3 cheaply.
- **An event-sourced ledger with asynchronous balance projections.** Not chosen: balance checks become eventually
  consistent, so overdrafts are possible.
- **A single-entry transactions table.** Not chosen: it cannot prove I4.
- **Optimistic locking with retries.** Not the starting point: hot accounts cause retry storms. It is measured as one
  candidate.
