# System design

This document answers how Atlas behaves: its API, how one instruction takes effect exactly once, how money is posted,
what can go wrong in each flow, and what each service stores. It uses the words of the [domain model](02-domain-model.md).

## Contents

1. [Public API](#1-public-api)
2. [Exactly once](#2-exactly-once)
3. [How an entry is posted](#3-how-an-entry-is-posted)
4. [State machines](#4-state-machines)
5. [Flows](#5-flows): [S1](#s1-take-a-payment), [S2](#s2-unmatched-credit), [S3](#s3-release), [S4](#s4-refund),
   [S5](#s5-payout-happy-path), [S6](#s6-payout-with-an-unknown-outcome), [S7](#s7-reconciliation),
   [S8](#s8-webhook-delivery) (S9 is in section 2)
6. [Data model](#6-data-model)
7. [Event topology](#7-event-topology)
8. [Reconciliation and webhook rules](#8-reconciliation-and-webhook-rules)

## 1. Public API

The API is REST under `/v1`. It is written first in OpenAPI, in `contracts/`, and then implemented.

| Area | Endpoints |
|---|---|
| Sellers | `POST /v1/sellers`, `GET /v1/sellers/{id}`, `GET /v1/sellers/{id}/balances`, `PUT /v1/sellers/{id}/payout-destination` |
| Payments | `POST /v1/payments`, `GET /v1/payments/{id}`, `POST /v1/payments/{id}/release`, `POST /v1/payments/{id}/refund` |
| Payouts | `POST /v1/payouts`, `GET /v1/payouts/{id}` |
| Webhooks | `POST /v1/webhook-endpoints`, `GET /v1/webhook-deliveries`, `POST /v1/webhook-deliveries/{id}/replay` |
| Operator | `/ops/v1/...`: marketplaces, ledger accounts, entries, trial balance, statements, breaks and their resolution, the attention queue |
| Bank-facing | `POST /bank/v1/credit-notifications`, `POST /bank/v1/transfer-status` |

- **Amounts** are `{"amount": 10000, "currency": "SGD"}`: a whole number of minor units (here, cents). This is 100.00.
- **Errors** use RFC 9457 problem details, a standard JSON shape for HTTP errors.
- **Marketplace credentials** are a key id and a signing secret. The secret never travels.
- **Signature.** Each request carries
  `Atlas-Signature: t=<unix time>,v1=<HMAC-SHA256 of "t.method.path.idempotency-key.body">`. HMAC is a signature made
  with a shared secret. A request outside a five-minute window is rejected. The signature covers the `Idempotency-Key`,
  so a captured request cannot be replayed under a new key.
- **Idempotency.** Every mutating request must carry `Idempotency-Key`.
- **Bank calls** into Atlas are signed too. `edge-api` verifies them and forwards to `payments`.

Internal calls are gRPC, defined in protobuf in `contracts/`: `ledger.v1.LedgerService`,
`payments.v1.PaymentsService`, `recon.v1.ReconService`, `webhooks.v1.WebhookService`.

Seller onboarding is synchronous. `edge-api` creates the seller and calls `payments.RegisterSeller`. That calls
`ledger.OpenAccount` twice (pending, available) and stores the wallet: the two account ids. Each step is idempotent, so
a retry finishes a half-done onboarding.

Creating a payment makes no bank call. Atlas assigns virtual account numbers from a prefix it owns.

## 2. Exactly once

Messages and requests can arrive more than once. Atlas accepts repeats and makes sure each has one effect (I5).

### The six layers

| # | Layer | Rule |
|---|---|---|
| 1 | Edge | `Idempotency-Key` per marketplace, kept 24 hours in the key-value store with a hash of the request and the stored response. Same key and same body returns the stored response. Same key and a different body is an error. A request still in flight is answered with a conflict. The in-flight mark is a 60-second lease: if `edge-api` dies mid-request, a retry after the lease takes over, which is safe because the command behind it is idempotent. |
| 2 | Commands | Aggregates are created under natural unique keys, for example a payment by marketplace and idempotency key. |
| 3 | Ledger | `idempotency_key` is unique on journal entries. A repeat returns the original entry. The same key with different content is an error. |
| 4 | Bank instructions | The payout id or refund id is sent to the bank as its idempotency key. |
| 5 | Messages | A consumer writes the message id into an `inbox` table in the same transaction as its effect. |
| 6 | Bank notifications | One bank credit per bank reference. |

### The outbox

A service must change its database and tell others about it. It cannot do both atomically with a message broker.

- A row is written to an `outbox` table in the same transaction as the state change.
- An in-process relay reads unpublished rows oldest first, publishes them in batches with an idempotent producer and
  marks them published.
- One relay runs at a time per service, guarded by a PostgreSQL advisory lock (a lock the application takes by name).
  Several relays taking rows in parallel could publish a key's events out of order.
- Delivery is at least once, in order per key.
- The age of the oldest unpublished row is a metric with an alert.

### S9: outbox and inbox

```mermaid
sequenceDiagram
    participant P as Producer service
    participant PDB as Producer database
    participant R as Outbox relay
    participant K as Kafka
    participant C as Consumer service
    participant CDB as Consumer database

    Note over P,PDB: BEGIN
    P->>PDB: change state
    P->>PDB: insert outbox row (event id)
    Note over P,PDB: COMMIT
    R->>PDB: read unpublished rows, oldest first
    R->>K: publish (event id)
    R->>PDB: mark published
    K->>C: deliver (event id)
    Note over C,CDB: BEGIN
    C->>CDB: insert inbox row (event id)
    C->>CDB: apply effect
    Note over C,CDB: COMMIT
    C->>K: commit offset
```

- A crash before the producer commits leaves no state change and no event.
- A crash after publishing and before marking publishes the event again. The inbox drops the repeat.
- A crash after the consumer commits and before the offset is committed redelivers the message. The inbox drops it.
- Events with different keys can arrive in any order. Consumers do not depend on order across keys.

### Saga steps that call the ledger

A saga is a process made of several local transactions. `payments` runs them. A step that moves money has three parts.

1. **Claim.** In a short transaction, write the ledger idempotency key of the step on the aggregate (`claim`). This
   succeeds only if the state allows the step and no other step holds the claim.
2. **Post.** Call `ledger.PostEntry` with that key, outside any `payments` transaction.
3. **Save.** In a second transaction, save the new state, clear the claim and write the outbox row.

The state is saved after the ledger has answered. If the process dies in between, the step runs again, the ledger
returns the same entry for the same key, and the state is saved then. The caller's retry runs it again, and so does a
recovery scheduler that picks up old claims. If the ledger refuses the entry, the claim is cleared.

The claim is needed because the ledger checks a seller's balance, not one payment's share of it. Without it, a release
and a refund of the same payment could both post while the seller has other held money. The claim is not a state.

## 3. How an entry is posted

This happens in `ledger`, and it is the only way a balance changes.

1. The domain validates the entry: debits equal credits (I1), one currency, amounts above zero, at least two postings.
2. Begin a transaction. Insert the journal entry under its unique idempotency key. On a conflict, load the existing
   entry. Return it if the content is the same. Fail with `IDEMPOTENCY_CONFLICT` if not.
3. Lock the accounts it touches with `SELECT ... FOR UPDATE`, in ascending account id order. One fixed order means no
   deadlocks.
4. Apply the postings to the balances and check each account's limit (I3). On a violation, roll back and answer
   `INSUFFICIENT_FUNDS`.
5. Update the balances, insert the postings, insert the outbox row (`EntryPosted`), commit.

A rolled-back entry leaves no trace, so its key can be used again.

### The hot account

`BANK_SAFEGUARDING` takes part in every movement through the bank. It has no limit to check, so its row lock is the only
reason postings queue behind each other.

Milestone 2 measures this baseline against at least two alternatives, for example:
- appending balance deltas that a background job folds into the balance;
- keeping no stored balance for unchecked accounts, and deriving it from postings plus snapshots.

The deep dive records the numbers and the decision. [ADR-0007](adr/0007-double-entry-ledger-with-stored-balances.md) is
amended then.

## 4. State machines

### Payment

```mermaid
stateDiagram-v2
    [*] --> AWAITING_PAYMENT
    AWAITING_PAYMENT --> HELD: "bank credit matches (payin)"
    AWAITING_PAYMENT --> EXPIRED: "expiry passes with no credit"
    HELD --> RELEASED: "release command (release)"
    HELD --> REFUNDING: "refund command (refund-reserve)"
    REFUNDING --> REFUNDED: "bank confirms (refund-settle)"
    REFUNDING --> HELD: "bank rejects (refund-return)"
    RELEASED --> [*]
    REFUNDED --> [*]
    EXPIRED --> [*]
```

- Entering `REFUNDING` also creates a bank instruction.
- A payment whose refund was rejected goes to the attention queue.

### Payout

```mermaid
stateDiagram-v2
    [*] --> REQUESTED
    REQUESTED --> DECLINED: "ledger refuses, no funds"
    REQUESTED --> RESERVED: "payout-reserve"
    RESERVED --> SUBMITTED: "bank accepted"
    RESERVED --> UNKNOWN: "timeout or server error"
    RESERVED --> SETTLED: "bank confirms (payout-settle)"
    RESERVED --> RETURNED: "bank rejects (payout-return)"
    UNKNOWN --> SUBMITTED: "enquiry, bank is working on it"
    UNKNOWN --> RESERVED: "enquiry, never received"
    SUBMITTED --> SETTLED: "bank confirms (payout-settle)"
    UNKNOWN --> SETTLED: "bank confirms (payout-settle)"
    SUBMITTED --> RETURNED: "bank rejects (payout-return)"
    UNKNOWN --> RETURNED: "bank rejects (payout-return)"
    DECLINED --> [*]
    SETTLED --> [*]
    RETURNED --> [*]
```

- A timeout is neither a failure nor a success.
- A final answer from the bank, settled or rejected, is accepted in `RESERVED`, `SUBMITTED` or `UNKNOWN`. This covers a
  bank that rejects the instruction outright, and a status that arrives before the acceptance was saved.
- Retrying is safe only because the same idempotency key is sent.
- A payout that stays `UNKNOWN` past a time limit raises an alert and joins the attention queue.
- The statement is the final judge. See [ADR-0012](adr/0012-unknown-bank-outcomes-are-a-state.md).

### Break

```mermaid
stateDiagram-v2
    [*] --> OPEN
    OPEN --> RESOLVED: "INGEST, ADJUST or EXPLAINED"
    RESOLVED --> [*]
```

### Delivery

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> DELIVERED: "2xx"
    PENDING --> RETRYING: "attempt fails"
    RETRYING --> DELIVERED: "2xx"
    RETRYING --> DEAD: "last attempt fails"
    DEAD --> PENDING: "replay"
    DELIVERED --> [*]
```

## 5. Flows

The examples use a payment of 100.00 with a fee of 3.00, and a payout of 50.00. "Key" means idempotency key. Every
ledger entry is one of the [recipes](02-domain-model.md#7-journal-entry-recipes).

### S1: take a payment

```mermaid
sequenceDiagram
    participant M as Marketplace
    participant E as edge-api
    participant P as payments
    participant L as ledger
    participant B as Bank
    participant Y as Buyer
    participant K as Kafka
    participant W as webhook-dispatcher

    M->>E: POST /v1/payments (Idempotency-Key)
    Note over E: verify signature, check the key
    E->>P: CreatePayment (Idempotency-Key)
    Note over P: one transaction: compute fee, assign virtual account,<br/>save AWAITING_PAYMENT and outbox row (PaymentCreated)
    P-->>E: virtual account and expiry
    E-->>M: virtual account and expiry
    Y->>B: transfer 100.00 to the virtual account
    B->>E: credit notification (bank reference)
    E->>P: IngestBankCredit (bank reference)
    Note over P: BEGIN, store bank credit RECEIVED under unique bank reference,<br/>match virtual account and amount, claim the payment, COMMIT
    P->>L: PostEntry key payin:{bank reference}
    Note over L: one transaction: debit BANK_SAFEGUARDING 100.00,<br/>credit SELLER_PENDING 100.00
    L-->>P: entry
    Note over P: BEGIN, credit MATCHED, payment HELD,<br/>outbox row (PaymentHeld), COMMIT
    P-->>E: accepted
    E-->>B: accepted
    B->>E: the same notification again (bank reference)
    E->>P: IngestBankCredit (bank reference)
    Note over P: bank reference already MATCHED, ignore
    P-->>E: acknowledged
    E-->>B: acknowledged
    P->>K: PaymentHeld (event id)
    K->>W: PaymentHeld (event id)
    W->>M: signed POST payment.held (event id)
```

- **Repeated `POST`.** The edge returns the stored response. If the edge record is gone, the unique marketplace and key
  on the payment returns the same payment.
- **Duplicate notification.** A finished credit is acknowledged and ignored. One still `RECEIVED` is resumed.
- **Crash after `PostEntry`.** The money is in the ledger and the payment is not yet `HELD`. The step runs again, gets
  the same entry and saves the state.
- **A second transfer for the same payment.** It has its own bank reference. It cannot take the claim or the state, so
  it follows S2.
- **Expiry running at the same moment.** The scheduler skips a claimed payment.
- **A notification delayed in transit.** The payment's state decides, not a comparison of clocks. A credit that finds
  the payment still `AWAITING_PAYMENT` is accepted. One that finds it `EXPIRED` follows S2. The expiry scheduler waits
  a short grace period after the expiry time, so a buyer who paid in time is not punished for a slow notification.

### S2: unmatched credit

A credit is unmatched when the amount is wrong, the payment has expired or the virtual account is unknown.

```mermaid
sequenceDiagram
    participant B as Bank
    participant E as edge-api
    participant P as payments
    participant L as ledger
    participant K as Kafka
    actor O as Operator

    B->>E: credit notification (bank reference)
    E->>P: IngestBankCredit (bank reference)
    Note over P: one transaction: store bank credit RECEIVED, no match
    P->>L: PostEntry key unmatched:{bank reference}
    Note over L: debit BANK_SAFEGUARDING, credit SUSPENSE<br/>(the amount received)
    L-->>P: entry
    Note over P: one transaction: credit UNMATCHED,<br/>outbox row (BankCreditUnmatched)
    P-->>E: accepted
    E-->>B: accepted
    P->>K: BankCreditUnmatched (event id)
    K->>E: BankCreditUnmatched (event id)
    Note over E: inbox row and attention queue item in one transaction
    O->>E: view the queue
    opt the operator assigns it to a payment
        O->>E: assign (Idempotency-Key)
        E->>P: assign credit to payment (Idempotency-Key)
        Note over P: claim the credit and the payment
        P->>L: PostEntry key suspense-assign:{bank reference}
        Note over L: debit SUSPENSE, credit SELLER_PENDING
        L-->>P: entry
        Note over P: one transaction: credit MATCHED, payment HELD,<br/>outbox row (PaymentHeld)
    end
```

- **Assign only what fits.** The payment must be `AWAITING_PAYMENT` and the amounts must be equal. `EXPIRED` is final,
  so money for an expired payment stays in `SUSPENSE`.
- **Two operators, or two clicks.** The claim lets one assignment through. The key `suspense-assign:{bank reference}`
  means one bank credit can leave `SUSPENSE` only once.
- **Crash after the `unmatched` entry.** The repeat or the recovery scheduler posts under the same key and gets the same
  entry.
- **Nobody acts.** The money stays in `SUSPENSE`, which is visible as a metric and alerted.

### S3: release

```mermaid
sequenceDiagram
    participant M as Marketplace
    participant E as edge-api
    participant P as payments
    participant L as ledger
    participant K as Kafka
    participant W as webhook-dispatcher

    M->>E: POST /v1/payments/{id}/release (Idempotency-Key)
    E->>P: ReleasePayment (Idempotency-Key)
    Note over P: one transaction: claim the HELD payment
    P->>L: PostEntry key release:{payment id}
    Note over L: one transaction: debit SELLER_PENDING 100.00,<br/>credit SELLER_AVAILABLE 97.00,<br/>credit MARKETPLACE_FEES 3.00
    L-->>P: entry
    Note over P: one transaction: RELEASED, outbox row (PaymentReleased)
    P-->>E: RELEASED
    E-->>M: RELEASED
    P->>K: PaymentReleased (event id)
    K->>W: PaymentReleased (event id)
    W->>M: signed POST payment.released (event id)
```

- **Release sent twice.** The key `release:{payment id}` allows one entry, whatever the request key is.
- **Release races a refund.** Only one can claim the payment. The other gets a conflict.
- **Crash after `PostEntry`.** The step runs again and gets the same entry.
- **Rounding.** The fee was fixed at creation. The seller's share is the amount minus the fee, so 97.00 + 3.00 = 100.00
  (I6).

### S4: refund

```mermaid
sequenceDiagram
    participant M as Marketplace
    participant E as edge-api
    participant P as payments
    participant L as ledger
    participant B as Bank
    participant K as Kafka
    participant W as webhook-dispatcher

    M->>E: POST /v1/payments/{id}/refund (Idempotency-Key)
    E->>P: RefundPayment (Idempotency-Key)
    Note over P: one transaction: claim the HELD payment, create the refund id
    P->>L: PostEntry key refund-reserve:{refund id}
    Note over L: debit SELLER_PENDING 100.00,<br/>credit REFUNDS_IN_TRANSIT 100.00
    L-->>P: entry
    Note over P: one transaction: REFUNDING, bank instruction,<br/>outbox row
    P-->>E: REFUNDING
    E-->>M: REFUNDING
    P->>B: send transfer (key = refund id), from the sender worker
    B-->>P: accepted
    B->>E: transfer status: settled (refund id, bank reference)
    E->>P: IngestTransferStatus (refund id, bank reference)
    Note over P: claim the refund outcome
    P->>L: PostEntry key refund-settle:{refund id}
    Note over L: debit REFUNDS_IN_TRANSIT 100.00,<br/>credit BANK_SAFEGUARDING 100.00
    L-->>P: entry
    Note over P: one transaction: REFUNDED, outbox row (PaymentRefunded)
    P->>K: PaymentRefunded (event id)
    K->>W: PaymentRefunded (event id)
    W->>M: signed POST payment.refunded (event id)
```

**Returned path.** If the bank rejects the transfer, `payments` posts `refund-return:{refund id}`: debit
`REFUNDS_IN_TRANSIT` 100.00, credit `SELLER_PENDING` 100.00. The payment goes back to `HELD` and into the attention
queue.

- **Timeout on send.** The outcome is unknown. The payment stays `REFUNDING`, and the same enquiry and resend rules as
  for payouts apply, under the refund id.
- **Worker crash after sending.** The instruction is sent again under the same refund id. The bank does not pay twice.
- **Status repeated or contradicted.** The claim and the state let one outcome through. A repeat changes nothing.
- **Status arrives before the acceptance is saved.** It is applied. A final answer from the bank is accepted in any
  state before the final ones, and the sender's late save then changes nothing.
- **A new refund after a return.** It has a new refund id, so it gets new keys.

### S5: payout, happy path

```mermaid
sequenceDiagram
    participant M as Marketplace
    participant E as edge-api
    participant P as payments
    participant L as ledger
    participant S as Sender worker (in payments)
    participant B as Bank
    participant K as Kafka
    participant W as webhook-dispatcher

    M->>E: POST /v1/payouts (Idempotency-Key)
    E->>P: CreatePayout (Idempotency-Key)
    Note over P: one transaction: save REQUESTED
    P->>L: PostEntry key payout-reserve:{payout id}
    Note over L: debit SELLER_AVAILABLE 50.00,<br/>credit PAYOUTS_IN_TRANSIT 50.00
    alt not enough available money
        L-->>P: INSUFFICIENT_FUNDS
        Note over P: one transaction: DECLINED, outbox row (PayoutDeclined)
        P-->>E: DECLINED
        E-->>M: DECLINED
    else reserved
        L-->>P: entry
        Note over P: one transaction: RESERVED, bank instruction row
        P-->>E: RESERVED
        E-->>M: RESERVED
        S->>B: send transfer (key = payout id)
        B-->>S: accepted
        Note over S: one transaction: SUBMITTED
        B->>E: transfer status: settled (payout id, bank reference)
        E->>P: IngestTransferStatus (payout id, bank reference)
        Note over P: claim the payout outcome
        P->>L: PostEntry key payout-settle:{payout id}
        Note over L: debit PAYOUTS_IN_TRANSIT 50.00,<br/>credit BANK_SAFEGUARDING 50.00
        L-->>P: entry
        Note over P: one transaction: SETTLED, outbox row (PayoutSettled)
        P->>K: PayoutSettled (event id)
        K->>W: PayoutSettled (event id)
        W->>M: signed POST payout.settled (event id)
    end
```

If the bank rejects the transfer, `payments` posts `payout-return:{payout id}`: debit `PAYOUTS_IN_TRANSIT` 50.00, credit
`SELLER_AVAILABLE` 50.00. The payout becomes `RETURNED`.

- **Two payouts racing for the same money.** The account row lock serialises them, and the second is refused (I3).
- **Crash between reserve and `RESERVED`.** The step runs again, gets the same entry and saves `RESERVED` with the
  instruction row. Nothing is sent before that row exists.
- **Crash after sending, before `SUBMITTED`.** The worker sends again under the same payout id.
- **Status arrives while still `RESERVED`.** It is applied. A final answer from the bank is accepted in any state
  before the final ones, and the sender's late save of `SUBMITTED` then changes nothing.
- **Status repeated.** `SETTLED` and `RETURNED` are final, and the settle key allows one entry.
- **No status ever arrives.** The enquiry scheduler also asks about payouts that have been `SUBMITTED` for too long.

### S6: payout with an unknown outcome

```mermaid
sequenceDiagram
    participant S as Sender worker (in payments)
    participant Q as Enquiry scheduler (in payments)
    participant B as Bank
    participant E as edge-api
    participant P as payments
    participant L as ledger
    participant K as Kafka

    Note over S,L: payout is RESERVED, 50.00 is in PAYOUTS_IN_TRANSIT
    S->>B: send transfer (key = payout id)
    Note over S,B: timeout, no answer
    Note over S: one transaction: UNKNOWN,<br/>outbox row (PayoutOutcomeUnknown)
    S->>K: PayoutOutcomeUnknown (event id)
    K->>E: for the attention queue
    loop with backoff until the bank gives an answer
        Q->>B: enquire about transfer (key = payout id)
    end
    alt the bank has it and is working on it
        B-->>Q: in progress
        Note over Q: SUBMITTED, money stays in PAYOUTS_IN_TRANSIT
        B->>E: transfer status: settled (payout id, bank reference)
        E->>P: IngestTransferStatus (payout id, bank reference)
        P->>L: PostEntry key payout-settle:{payout id}
        Note over L: debit PAYOUTS_IN_TRANSIT 50.00,<br/>credit BANK_SAFEGUARDING 50.00
        L-->>P: entry
        Note over P: one transaction: SETTLED, outbox row (PayoutSettled)
    else the bank never received it
        B-->>Q: not found
        Note over Q: RESERVED, money stays in PAYOUTS_IN_TRANSIT
        S->>B: send transfer again (key = payout id)
    end
```

- **Money is safe throughout.** It left `SELLER_AVAILABLE` at reservation. It stays in `PAYOUTS_IN_TRANSIT` until the
  bank confirms or rejects, so it can be neither spent twice nor lost.
- **"Not found", but the first request is still travelling.** Both carry the payout id, so the bank pays once.
- **The enquiry also times out.** Nothing changes. It is tried again later.
- **The enquiry answers settled or rejected.** `UNKNOWN` moves straight to `SETTLED` or `RETURNED`, with the settle or
  return entry.
- **Too long in `UNKNOWN`.** An alert fires and the payout shows in the attention queue.

### S7: reconciliation

```mermaid
sequenceDiagram
    participant B as bank-sim
    participant S3 as S3
    participant Q as SQS
    participant R as recon
    participant L as ledger
    participant P as payments
    participant E as edge-api
    actor O as Operator

    Note over L,R: EntryPosted events through Kafka have already filled<br/>the recon table of bank postings
    B->>S3: write statement file
    S3->>Q: object created
    R->>Q: receive message
    R->>S3: read file as a stream
    Note over R: one transaction: statement and lines,<br/>unique on object key and checksum
    R->>Q: delete message
    Note over R: MATCHING: pair lines and postings by bank reference,<br/>open breaks, run the two proofs
    Note over R: RECONCILED or HAS_BREAKS,<br/>outbox rows (BreakOpened)
    R->>E: BreakOpened through Kafka (event id)
    O->>E: resolve a break (Idempotency-Key)
    E->>R: resolve break (Idempotency-Key)
    alt INGEST
        R->>P: IngestBankCredit or IngestTransferStatus (bank reference)
        Note over P: the normal path: S1 or S2 for a credit,<br/>S4 or S5 for a debit
    else ADJUST
        R->>L: PostEntry key recon-adjust:{break id}
        Note over L: between BANK_SAFEGUARDING and SUSPENSE,<br/>direction set by the break
        L-->>R: entry
    else EXPLAINED
        Note over R: written reason, no entry
    end
    Note over R: one transaction: break RESOLVED,<br/>outbox row (BreakResolved)
```

- **The queue delivers twice.** The object key and checksum are already stored, so nothing is loaded again.
- **Crash during parsing.** The transaction rolls back and the message returns to the queue.
- **`EntryPosted` is late.** A line may find no posting yet. The posting matches it when it arrives, so matching can run
  again for open lines.
- **Resolve clicked twice.** A break is resolved once. `recon-adjust:{break id}` allows one entry.
- **The credit also arrives by notification while `INGEST` runs.** One bank credit per bank reference.
- **A debit on the statement for a payout still `UNKNOWN`.** The line has no posting yet, so it opens
  `MISSING_IN_LEDGER`. `INGEST` replays it to `payments` as a settled transfer status, and the payout settles by its
  normal path. This is how the statement acts as the final judge.
- **Matching before the events have caught up.** `recon` matches a statement only after its consumer of
  `ledger.entries.v1` has passed the statement's cut-off time.

A statement with breaks becomes `RECONCILED` only when none is open (I7).

### S8: webhook delivery

```mermaid
sequenceDiagram
    participant K as Kafka
    participant W as webhook-dispatcher
    participant D as webhooks database
    participant SM as Secrets Manager
    participant M as Marketplace
    actor O as Operator

    K->>W: payment or payout event (event id)
    Note over W,D: BEGIN
    W->>D: inbox row (event id)
    W->>D: one delivery PENDING per subscribed endpoint
    Note over W,D: COMMIT
    W->>K: commit offset
    W->>SM: read the signing secret
    loop until delivered or the last attempt
        W->>M: signed POST (event id)
        alt 2xx
            M-->>W: 2xx
            W->>D: attempt recorded, DELIVERED
        else error or timeout
            W->>D: attempt recorded, RETRYING or DEAD
        end
    end
    opt replay of a DEAD delivery
        O->>W: replay through edge-api
        W->>D: PENDING
    end
```

- **Event consumed twice.** The inbox and the unique event and endpoint stop a second delivery.
- **Crash after the marketplace accepted, before recording.** The POST is sent again. The marketplace treats the event
  id as an idempotency key.
- **Events out of order.** Order is not guaranteed. The payload carries a snapshot of the resource.
- **A slow or broken endpoint.** A timeout, a cap on concurrent sends and a circuit breaker keep it from blocking others.
- **The marketplace replays too.** `POST /v1/webhook-deliveries/{id}/replay` does the same as the operator's replay.

## 6. Data model

One database per service, with key columns only. There are no foreign keys and no queries across databases
([ADR-0011](adr/0011-postgresql-per-service.md)).

### `ledger`

```mermaid
erDiagram
    accounts ||--o{ postings : "is touched by"
    journal_entries ||--|{ postings : "consists of"
    journal_entries |o--o| journal_entries : "reverses"
    accounts {
        uuid id PK
        uuid marketplace_id "null for platform accounts"
        text type
        text owner_ref
        char currency
        text normal_side
        boolean allow_negative
        bigint balance_minor
        bigint version
    }
    journal_entries {
        uuid id PK
        text idempotency_key UK
        uuid marketplace_id
        text kind
        text reference
        text bank_reference
        uuid reverses_entry_id FK
        timestamptz effective_at
        timestamptz created_at
    }
    postings {
        uuid id PK
        uuid entry_id FK
        uuid account_id FK
        text side
        bigint amount_minor
        char currency
    }
    outbox {
        uuid event_id PK
        bytea payload
        timestamptz published_at
    }
```

### `payments`

```mermaid
erDiagram
    seller_wallets ||--o| payout_destinations : "pays out to"
    seller_wallets ||--o{ payments : "receives"
    seller_wallets ||--o{ payouts : "withdraws"
    fee_rules ||--o{ payments : "prices"
    payments ||--o{ bank_credits : "is paid by"
    payments ||--o{ refunds : "is refunded by"
    refunds ||--o| bank_instructions : "sends"
    payouts ||--o| bank_instructions : "sends"
    payments {
        uuid id PK
        uuid marketplace_id
        uuid seller_id
        text idempotency_key
        bigint amount_minor
        bigint fee_minor
        char currency
        text virtual_account UK
        text state
        text claim
        timestamptz expires_at
    }
    bank_credits {
        text bank_reference PK
        uuid payment_id FK
        bigint amount_minor
        text state
        text claim
    }
    refunds {
        uuid id PK
        uuid payment_id FK
        text state
        text claim
    }
    payouts {
        uuid id PK
        uuid marketplace_id
        uuid seller_id
        text idempotency_key
        bigint amount_minor
        text state
        text claim
    }
    bank_instructions {
        uuid id PK "payout id or refund id"
        text bank_reference
        timestamptz next_attempt_at
    }
    fee_rules {
        uuid marketplace_id PK
        integer rate_bps
        bigint fixed_minor
    }
    seller_wallets {
        uuid seller_id PK
        uuid marketplace_id
        uuid pending_account_id
        uuid available_account_id
    }
    payout_destinations {
        uuid seller_id PK
        bytea account_number_encrypted
        text last_four
    }
    outbox {
        uuid event_id PK
        timestamptz published_at
    }
    inbox {
        uuid message_id PK
    }
```

- `payments` and `payouts` are unique on marketplace and idempotency key.
- Every tenant-owned table carries `marketplace_id`. The diagram shows it only where it matters to a key.

### `recon`

```mermaid
erDiagram
    statements ||--|{ statement_lines : "has"
    statement_lines ||--o| matches : "is matched by"
    ledger_bank_postings ||--o| matches : "is matched by"
    statements ||--o{ breaks : "raises"
    statements {
        uuid id PK
        text object_key UK
        text checksum
        date statement_date
        bigint opening_minor
        bigint closing_minor
        text state
    }
    statement_lines {
        uuid id PK
        uuid statement_id FK
        text bank_reference
        text direction
        bigint amount_minor
    }
    ledger_bank_postings {
        uuid entry_id PK
        text bank_reference
        text side
        bigint amount_minor
        timestamptz effective_at
    }
    matches {
        uuid line_id PK
        uuid entry_id FK
    }
    breaks {
        uuid id PK
        uuid statement_id FK
        text kind
        bigint amount_minor
        text state
        text resolution
        text resolved_by
        text reason
    }
    inbox {
        uuid message_id PK
    }
    outbox {
        uuid event_id PK
        timestamptz published_at
    }
```

### `webhooks`

```mermaid
erDiagram
    endpoints ||--o{ deliveries : "receives"
    deliveries ||--o{ attempts : "has"
    endpoints {
        uuid id PK
        uuid marketplace_id
        text url
        text event_types
        text secret_ref
    }
    deliveries {
        uuid id PK
        uuid endpoint_id FK
        uuid event_id
        text state
        integer attempt_count
        timestamptz next_attempt_at
    }
    attempts {
        uuid id PK
        uuid delivery_id FK
        integer status_code
        timestamptz attempted_at
    }
    inbox {
        uuid message_id PK
    }
```

`deliveries` is unique on event and endpoint.

### `edge`

```mermaid
erDiagram
    marketplaces ||--o{ sellers : "has"
    marketplaces ||--o{ api_keys : "owns"
    marketplaces |o--o{ console_roles : "scopes"
    marketplaces {
        uuid id PK
        text name
        text state
    }
    sellers {
        uuid id PK
        uuid marketplace_id FK
        text display_name
        text state
    }
    api_keys {
        text key_id PK
        uuid marketplace_id FK
        bytea secret_encrypted
        text state
    }
    console_roles {
        text subject PK
        text role
        uuid marketplace_id FK "null for operators"
    }
```

### Database rules

- Amounts are `BIGINT` minor units with a `CHAR(3)` currency ([ADR-0006](adr/0006-money-as-integer-minor-units.md)).
- Identifiers are time-ordered UUIDs.
- Timestamps are `TIMESTAMPTZ` in UTC.
- The application's database role may only `INSERT` and `SELECT` on the journal tables, so privileges enforce I2.
- Accounts carry `CHECK (allow_negative OR balance_minor >= 0)`, a second guard for I3.
- Row-level security is a second line of defence for tenants
  ([ADR-0014](adr/0014-identity-tenancy-and-isolation.md)).

## 7. Event topology

```mermaid
flowchart LR
    LED["ledger"]
    PAY["payments"]
    REC["recon"]
    T1[["ledger.entries.v1"]]
    T2[["payments.events.v1"]]
    T3[["recon.events.v1"]]
    WH["webhook-dispatcher"]
    EDGE["edge-api"]

    LED --> T1 --> REC
    PAY --> T2
    T2 --> WH
    T2 --> EDGE
    REC --> T3 --> EDGE
```

| Topic | Key | Published by | Consumed by |
|---|---|---|---|
| `ledger.entries.v1` | entry id | `ledger` | `recon` |
| `payments.events.v1` | The id of the aggregate the event is about: payment id, payout id, or seller id for `PayoutDestinationChanged` | `payments` | `webhook-dispatcher`, `edge-api` |
| `recon.events.v1` | statement id | `recon` | `edge-api` |

- Each topic has a dead-letter topic with the suffix `.dlq`.
- Payloads are protobuf. Schemas are compiled in from `contracts/`. There is no schema registry at first.
- Every event has an envelope: event id, type, time it happened, marketplace id.
- Trace context travels in headers.
- A message that keeps failing goes to the dead-letter topic after a bounded number of attempts and raises an alert.
- Offsets are committed after the database transaction.
- `edge-api` consumes only to fill the operator attention queue.

See [ADR-0009](adr/0009-kafka-and-protobuf-for-events.md).

## 8. Reconciliation and webhook rules

### Statement file

Comma-separated. A header with the account, date, opening balance and closing balance. Then one line per movement:

| Field | Meaning |
|---|---|
| Bank reference | The bank's identifier for the movement |
| Value date | The day the money moved |
| Direction | Credit or debit |
| Amount | Minor units |
| Reference | The virtual account or instruction reference |
| Narrative | Free text |

For payouts and refunds, the bank's own reference for the transfer is stored on the settle entry, so it can be matched
to the statement line.

### Break kinds

| Kind | Meaning |
|---|---|
| `MISSING_IN_LEDGER` | The bank has a line and the ledger has no posting. |
| `MISSING_AT_BANK` | The ledger has a posting, the statement has no line, and the grace period has passed. |
| `AMOUNT_MISMATCH` | Both exist and the amounts differ. |
| `DUPLICATE_LINE` | The statement repeats a movement. |

### Resolutions

| Resolution | What it does |
|---|---|
| `INGEST` | Replays the bank's fact through the normal Payments path: a missed credit as a bank credit, a missed debit as a settled transfer status. |
| `ADJUST` | Posts a `recon-adjust:{break id}` entry through `SUSPENSE`. |
| `EXPLAINED` | Posts no entry and records a written reason. Allowed only for a difference that needs no entry: a line the bank repeated in the file, or a timing difference that a later statement closes. |

### Proofs

Each statement must pass two proofs:
1. Opening balance plus lines equals closing balance.
2. The ledger's `BANK_SAFEGUARDING` balance at the cut-off equals the closing balance once open breaks are taken into
   account. Postings still inside the grace period are listed as timing differences. `recon` computes the ledger side
   from its own table of bank postings, which holds each posting's time. The invariant checker separately proves that
   this table equals the ledger's own postings on that account.

A lasting money difference must be closed with `INGEST` or `ADJUST`. If one is marked `EXPLAINED` instead, proof 2 fails
on the next statement and a new break opens.

### Webhooks

| Rule | Value |
|---|---|
| Attempts | At about 0 seconds, 1 minute, 5 minutes, 30 minutes, 2 hours, 6 hours and 12 hours, with jitter. Then `DEAD`. |
| Timeout | Ten seconds per attempt. |
| Signature | `Atlas-Signature: t=...,v1=...`, HMAC-SHA256 with the endpoint's secret from Secrets Manager. |
| Protection | A cap on concurrent sends and a circuit breaker, both per endpoint. A circuit breaker stops sending for a while after repeated failures. |
| Payload | Event id, type, creation time, a snapshot of the resource. |
| Order | Not guaranteed. The marketplace treats the event id as an idempotency key. |
| URLs | Those that resolve to private or link-local addresses are refused, at registration and again at send time. |
| Redirects | Not followed. |
