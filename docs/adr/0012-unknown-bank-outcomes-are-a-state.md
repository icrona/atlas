# ADR-0012: Unknown bank outcomes are a state

- Status: Accepted
- Date: 2026-12-31

## Context

A transfer request can time out after the bank has already sent the money. Atlas then does not know whether it was
paid. Guessing wrong either pays twice or leaves a seller unpaid.

## Decision

- Every bank instruction carries an idempotency key: the payout id or the refund id.
- A timeout or a server error leads to `UNKNOWN`, never to failure or success.
- It is resolved by enquiry under the same key, with backoff.
- "Not found" means: send again under the same key.
- Past a time limit it raises an alert and joins the attention queue.
- The statement is the final judge. A statement debit with no ledger posting is replayed to Payments as a settled
  transfer status, and the payout or refund settles by its normal path.
- The money waits in the in-transit account.

The payout states are in [the system design](../04-system-design.md#payout).

## Consequences

Better:
- A timeout cannot cause a double payment or a wrong ledger.
- Uncertain money is visible and counted.

Costs:
- More states, and an operator queue.
- It relies on the bank supporting idempotency keys and enquiry. With a bank that does not, the fallback is never to
  retry automatically and to wait for the statement.

## Alternatives considered

- **Treat a timeout as failure and give the money back.** Not chosen: it pays twice if the bank did pay.
- **Treat a timeout as success.** Not chosen: the seller is unpaid while the ledger says paid.
- **Retry without a key.** Not chosen: it pays twice.
