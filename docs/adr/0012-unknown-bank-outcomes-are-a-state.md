# ADR-0012: Unknown bank outcomes are a state

- Status: Proposed
- Date: 2026-12-31

## Context

A transfer request can time out after the bank has already sent the money. Atlas then does not know whether it was
paid. Guessing wrong either pays twice or leaves a seller unpaid.

## Decision

**Sending**
- Every bank instruction carries an idempotency key: the payout id or the refund id. Both ids are made from the scope
  and key of the command that created them, in separate namespaces
  ([ADR-0008](0008-consistency-without-distributed-transactions.md)).
- A sent instruction is `RESERVED`. Accepted leads to `SUBMITTED`. A final answer leads to `SETTLED` or `RETURNED`.
- A send answered 429 was not accepted. The state stays `RESERVED` and the send is retried with the same backoff.
- A send answered 5xx, or a timeout, leads to `UNKNOWN`, never to failure or success.
- Any other client error (HTTP 4xx) that rejects the instruction is a final "rejected", and leads to `RETURNED`.

**Enquiring**
- Enquiries are made only for `UNKNOWN`, under the same key. The wait starts at 5 seconds and doubles up to 5 minutes.
  The enquiry runs until the outcome is known.
- An instruction `SUBMITTED` with no final status for 15 minutes becomes `UNKNOWN`, and is announced.
- The enquiry's answer:
  - settled or rejected: final;
  - "not found": the instruction goes from `UNKNOWN` back to `RESERVED` and is sent again with the same key;
  - "in progress": back to `SUBMITTED`. The 15 minutes start again, with no second announcement;
  - HTTP 429 or 5xx: retried;
  - any other 4xx: stays `UNKNOWN` and is announced at once, with the reason `ENQUIRY_REJECTED`. The enquiry carries on
    at the 5-minute ceiling.
- An instruction that has been `UNKNOWN` for 15 minutes is announced, if it was not already.
- To announce is to publish `PayoutOutcomeUnknown` or `RefundOutcomeUnknown`. It raises an alert and the instruction
  joins the attention queue.
- An instruction still `RESERVED`, `SUBMITTED` or `UNKNOWN` 24 hours after its money was reserved is announced with the
  reason `NOT_FINAL_AFTER_24_HOURS`, unless an unknown outcome was already announced for it. An alert fires on any such
  instruction.
- The money waits in the in-transit account.

**Operator close**
- An operator with `ops_agent` can mark an instruction as not paid, with a written reason. It must be `RESERVED`,
  `SUBMITTED` or `UNKNOWN`, at least 24 hours after its money was reserved.
- The request carries `bank_confirmed`: the operator states that the bank confirmed, outside the API, that the
  instruction was not paid and will not be. Without it the mark is refused with `VALIDATION_FAILED`. It is kept in the
  audit trail.
- This also covers a bank that answers "in progress" or 429 for ever.
- It follows the normal return path and ends `RETURNED`. If a statement later shows the debit, the late settle below
  applies.
- `payout.returned` and `payment.refund_returned` carry `reason`: `REJECTED_BY_BANK`, `MARKED_NOT_PAID` or
  `SETTLE_REVERSED`. The domain events `PayoutReturned` and `RefundReturned` carry it too.

**Final states**
- `SETTLED` and `RETURNED` are final for commands, notifications and enquiries.
- A status notification or an enquiry answer that names no instruction Atlas knows, or that contradicts a final state,
  is not applied and not posted. It raises `BankStatusContradicted` for the attention queue.
- Only a statement can correct a final state, and at most once in each direction.

**The statement**
- The statement is the final judge. Every bank status and every statement line carries the bank's value time, and settle
  entries use it.
- A debit on the statement with no ledger posting is sent to Payments, which posts exactly one entry for it.
- For an instruction that is still open, it settles by the normal path, for the instruction's amount. A different amount
  at the bank becomes an `AMOUNT_MISMATCH` break, and the write-off names the difference in suspense (money whose owner
  is not yet known).
- **Late settle.** The instruction is `RETURNED` but the statement shows the debit. Payments takes the money from where
  the return put it, and the instruction becomes `SETTLED`. This needs the money to be still there. If another step has
  claimed a row it needs, the line waits and is tried again.
- **Unmatched debit.** The debit names no instruction Atlas knows, or the instruction is `SETTLED` under another bank
  reference, or a late settle is not possible. Payments records a bank debit, posts it from suspense and puts it on the
  attention queue.
- **Settle reversal.** A ledger entry says an instruction settled, and no statement shows the debit. An operator can
  reverse it, and the instruction becomes `RETURNED`. Where the reversal is not possible, only a write-off remains.

The payout states are in [the system design](../04-system-design.md#payout).

## Consequences

Better:
- Atlas's own retries cannot pay twice: a timeout leads to `UNKNOWN`, and every resend uses the same key. A wrong mark
  as not paid can (see the declared limit below).
- Uncertain money is visible and counted.
- Every movement the bank reports on a statement reaches the ledger.
- A wrong "rejected" or a wrong "settled" from the bank can be corrected from the statement.

Costs:
- More states, and an operator queue.
- A marketplace can see a payout returned and later settled, or settled and later returned.
- **Declared limit: an operator close can be wrong.**
  - If the bank did pay, and the marketplace sends a new payout or refund after the mark, the same person is paid twice.
    Atlas's own retries cannot cause that; a wrong mark can.
  - If the seller has spent any part of the returned money, the ledger refuses the late settle and the **whole** amount
    is a shortfall. For a refund, "spent" means the payment was released or refunded again.
- It relies on the bank supporting idempotency keys and enquiry. With a bank that does not, the fallback is never to
  retry automatically and to wait for the statement.

## Alternatives considered

- **Treat a timeout as failure and give the money back.** Not chosen: it pays twice if the bank did pay.
- **Treat a timeout as success.** Not chosen: the seller is unpaid while the ledger says paid.
- **Retry without a key.** Not chosen: it pays twice.
