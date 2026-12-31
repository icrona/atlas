# Domain model

This document fixes the language and the boundaries. The words in the glossary are the names used in code, APIs,
events and the console.

## 1. How it was derived

The model comes from event storming the journeys in [the scope](01-scope.md): list what happens, in order, in the
past tense; mark who or what caused it; then draw lines where the language changes.

**Taking and holding a payment (J2)**

`PaymentCreated` → the buyer transfers → `BankCreditReceived` → `PaymentHeld`
- or `BankCreditUnmatched`, when the amount, the timing or the virtual account is wrong
- or `PaymentExpired`, when no money arrives in time

**Releasing or refunding (J3, J4)**

`PaymentHeld` → `PaymentReleased`

`PaymentHeld` → `RefundStarted` → `PaymentRefunded`
- or `RefundReturned`, when the bank cannot send the money back

**Paying out (J5)**

`PayoutRequested` → `PayoutReserved` → `PayoutSubmitted` → `PayoutSettled`
- or `PayoutDeclined`, when the available balance is too low and nothing moves
- or `PayoutReturned`, when the bank rejects the transfer and the money goes back to the seller
- or `PayoutOutcomeUnknown`, when the bank does not answer; it later becomes settled or returned

**Reconciling (J6)**

`StatementReceived` → `StatementLineMatched`, many times → `StatementReconciled`
- or `BreakOpened` → `BreakResolved`

**Underneath all of them**

`EntryPosted`: every movement of money is one journal entry in the ledger.

## 2. Bounded contexts

| Context | Kind | What it is responsible for | What it must not know | Service |
|---|---|---|---|---|
| **Ledger** | Core | Accounts, journal entries, balances. Guards I1 to I4. | Payments, sellers, banks. It sees only accounts and entries. | `ledger` (Java) |
| **Payments** | Core | The life of a payment, a refund and a payout. Talks to the bank. Decides which entries to post. | How balances are stored or locked. | `payments` (Java) |
| **Reconciliation** | Supporting | Statements, matching, breaks and their resolution. Guards I7. | Why an entry was posted. | `recon` (Go) |
| **Notifications** | Generic | Webhook endpoints and deliveries. | What an event means. | `webhook-dispatcher` (Go) |
| **Tenancy and Access** | Supporting | Marketplaces, sellers, API keys, console roles. The public API. Guards I8 at the edge. | Money. | `edge-api` (Go) |
| **Bank** | External | The real account, transfers and statements. | Anything about Atlas. | `bank-sim` (Go), simulated |

## 3. Context map

```mermaid
flowchart LR
    MKT["Marketplace systems<br/>external"]
    BANK["Bank<br/>external, simulated"]

    subgraph ATLAS["Atlas"]
        TA["Tenancy and Access<br/>supporting"]
        PAY["Payments<br/>core"]
        LED["Ledger<br/>core"]
        REC["Reconciliation<br/>supporting"]
        NOTI["Notifications<br/>generic"]
    end

    MKT -->|"REST: open host service"| TA
    TA -->|"commands: customer to supplier"| PAY
    PAY -->|"post entry: customer to supplier"| LED
    PAY <-->|"anti-corruption layer"| BANK
    BANK -.->|"statement file: anti-corruption layer"| REC
    LED -.->|"EntryPosted: published language"| REC
    REC -->|"adjustment entries"| LED
    PAY -.->|"payment and payout events: published language"| NOTI
    NOTI -->|"signed webhooks"| MKT
```

Solid arrows are calls. Dotted arrows are events or files.

- **Payments is a customer of Ledger.** Ledger offers a small, stable service: post an entry, read a balance. Payments
  decides what to post; Ledger decides whether it may be posted.
- **The bank sits behind anti-corruption layers.** The bank's words (transfer, credit notification, statement line)
  are translated at the edge of Payments and Reconciliation and never appear in their domain code.
- **Events are a published language.** Their schemas live in `contracts/`, are versioned, and are checked for
  breaking changes. A consumer depends on the schema, never on the producer's tables.
- **Nothing is shared but identifiers and the shape of money.** There is no shared database and no shared domain
  library. Each service has its own `Money` type; the contract fixes how money looks on the wire.

## 4. Glossary

| Term | Meaning | Context |
|---|---|---|
| Marketplace | A customer of Atlas and a tenant. Everything it owns is invisible to other marketplaces. | Tenancy and Access |
| Seller | Someone who sells on one marketplace and is paid through Atlas. | Tenancy and Access |
| Buyer | The person who pays for an order. Atlas knows the buyer only as the sender of a bank transfer. | Payments |
| Operator | Atlas staff. | Tenancy and Access |
| Wallet | A seller's two balances: pending and available. | Payments |
| Payment | Money a buyer owes for one order, to be paid by bank transfer. Always a pay-in. | Payments |
| Virtual account | An account number given to one payment, so an incoming transfer can be matched to it. | Payments |
| Bank credit | An incoming transfer, as reported by the bank. | Payments |
| Hold | The state of money that has arrived but still belongs to the order. | Payments |
| Release | Moving held money to the seller's available balance, minus the fee. | Payments |
| Fee | The marketplace's commission on a payment. | Payments |
| Refund | Sending the full held amount back to the buyer. | Payments |
| Payout | Sending available money to the seller's bank account. Always a pay-out. | Payments |
| Payout destination | The seller's bank account. | Payments |
| Bank instruction | A request Atlas sends to the bank to move money out. | Payments |
| Account | A named place in the ledger where value sits. Not a bank account. | Ledger |
| Journal entry | One balanced, immutable record of a movement of money. | Ledger |
| Posting | One line of a journal entry: an account, a side and an amount. | Ledger |
| Debit, credit | The two sides of a posting. | Ledger |
| Balance | The net of all postings on an account. | Ledger |
| Reversal | A journal entry that undoes an earlier one and points at it. | Ledger |
| Safeguarding account | The bank account that holds all customer money, and the ledger account that mirrors it. | Ledger, Reconciliation |
| Suspense | Where money goes when Atlas does not yet know whose it is. | Ledger |
| Trial balance | The list of all account balances. Debits must equal credits. | Ledger |
| Statement | The bank's record of one day on the safeguarding account. | Reconciliation |
| Statement line | One movement on a statement. | Reconciliation |
| Match | A statement line paired with a ledger posting. | Reconciliation |
| Break | A difference between the statement and the ledger that needs an explanation. | Reconciliation |
| Webhook endpoint | A URL a marketplace registers to be told of events. | Notifications |
| Delivery | One event to be sent to one endpoint, with its attempts. | Notifications |
| Idempotency key | A caller-chosen name for one instruction. The same key always produces the same single effect. | All |

Two words are easy to confuse and are kept apart everywhere: an **account** is in the ledger; a **bank account** is
at a bank.

## 5. Aggregates and invariants

An aggregate is a cluster of objects changed together, in one transaction, through one entry point.

### Ledger

| Aggregate | Holds | Invariants it guards |
|---|---|---|
| **Account** | Type, owner reference, currency, normal side, whether it may go negative, balance | The balance never breaks the account's limit (I3). The currency never changes. |
| **Journal entry** | Idempotency key, kind, reference, postings, the entry it reverses | At least two postings. Debits equal credits (I1). One currency. Amounts above zero. Never changed after it is written (I2). One entry per idempotency key (I5). |

Posting an entry writes the entry and updates every account it touches in a single database transaction. This is the
only way a balance changes.

### Payments

| Aggregate | Holds | Invariants it guards |
|---|---|---|
| **Payment** | Marketplace, seller, order reference, amount, fee, virtual account, expiry, state | Moves only along its state machine. The fee is fixed at creation, and fee plus seller share equals the amount (I6). Held at most once, released or refunded at most once. |
| **Payout** | Marketplace, seller, amount, destination, state | Money is reserved before the bank is asked. The bank is asked under one idempotency key. Settled or returned exactly once (I5). |
| **Refund** | Payment, amount, state | Follows the same rules as a payout towards the bank. Settled or returned exactly once (I5). While it runs, its payment stays `REFUNDING`. |
| **Bank credit** | Bank reference, virtual account, amount, sender, state | One record per bank reference, however often the bank repeats itself (I5). |
| **Fee rule** | Rate in basis points, fixed amount, per marketplace | Rounds half up to the cent. Never produces a fee above the amount. |

### Reconciliation

| Aggregate | Holds | Invariants it guards |
|---|---|---|
| **Statement** | Bank account, date, opening and closing balance, lines, state | Opening balance plus lines equals closing balance. Loaded once per file. Reconciled only when it has no open break (I7). |
| **Break** | Kind, amount, the line or the posting it concerns, state, resolution | Resolved once, with a reason and the operator who did it. |

### Notifications

| Aggregate | Holds | Invariants it guards |
|---|---|---|
| **Webhook endpoint** | Marketplace, URL, subscribed event types, a reference to its signing secret | The URL points outside Atlas's own network. |
| **Delivery** | Event, endpoint, state, attempts, next attempt time | One delivery per event and endpoint. Attempts stop at the limit. |

### Tenancy and Access

| Aggregate | Holds | Invariants it guards |
|---|---|---|
| **Marketplace** | Name, state, API keys | An API key belongs to exactly one marketplace. Its secret is stored encrypted and shown only once. |
| **Seller** | Marketplace, display name, state | A seller belongs to exactly one marketplace, for ever (I8). |

## 6. The chart of accounts

Every account is in Singapore dollars. Assets are debit-normal; what Atlas owes is credit-normal.

| Account type | Normal side | One per | May go below zero | Purpose |
|---|---|---|---|---|
| `BANK_SAFEGUARDING` | Debit | Platform | Yes, unchecked | Mirrors the bank account. The hot account. |
| `SELLER_PENDING` | Credit | Seller | No | Held money that still belongs to orders. |
| `SELLER_AVAILABLE` | Credit | Seller | No | Money the seller can withdraw. |
| `MARKETPLACE_FEES` | Credit | Marketplace | No | Fees the marketplace has earned. |
| `PAYOUTS_IN_TRANSIT` | Credit | Marketplace | No | Reserved for payouts the bank has not confirmed. |
| `REFUNDS_IN_TRANSIT` | Credit | Marketplace | No | Reserved for refunds the bank has not confirmed. |
| `SUSPENSE` | Credit | Platform | Yes, alerted | Money whose owner is not yet known. |

Promise I4 in these terms: the balance of `BANK_SAFEGUARDING` equals the sum of all the others.

## 7. Journal entry recipes

Every business event maps to exactly one entry. The idempotency key makes a repeat harmless. The example is a payment
of 100.00 with a fee of 3.00, and a payout of 50.00.

| Business event | Debit | Credit | Idempotency key |
|---|---|---|---|
| Bank credit matched to a payment | `BANK_SAFEGUARDING` 100.00 | `SELLER_PENDING` 100.00 | `payin:{bank reference}` |
| Bank credit not matched | `BANK_SAFEGUARDING` | `SUSPENSE` | `unmatched:{bank reference}` |
| Operator assigns suspense to a payment | `SUSPENSE` | `SELLER_PENDING` | `suspense-assign:{bank reference}` |
| Payment released | `SELLER_PENDING` 100.00 | `SELLER_AVAILABLE` 97.00, `MARKETPLACE_FEES` 3.00 | `release:{payment id}` |
| Refund started | `SELLER_PENDING` 100.00 | `REFUNDS_IN_TRANSIT` 100.00 | `refund-reserve:{refund id}` |
| Refund settled by the bank | `REFUNDS_IN_TRANSIT` 100.00 | `BANK_SAFEGUARDING` 100.00 | `refund-settle:{refund id}` |
| Refund returned by the bank | `REFUNDS_IN_TRANSIT` 100.00 | `SELLER_PENDING` 100.00 | `refund-return:{refund id}` |
| Payout reserved | `SELLER_AVAILABLE` 50.00 | `PAYOUTS_IN_TRANSIT` 50.00 | `payout-reserve:{payout id}` |
| Payout settled by the bank | `PAYOUTS_IN_TRANSIT` 50.00 | `BANK_SAFEGUARDING` 50.00 | `payout-settle:{payout id}` |
| Payout returned by the bank | `PAYOUTS_IN_TRANSIT` 50.00 | `SELLER_AVAILABLE` 50.00 | `payout-return:{payout id}` |
| Reconciliation adjustment | `BANK_SAFEGUARDING` or `SUSPENSE` | `SUSPENSE` or `BANK_SAFEGUARDING` | `recon-adjust:{break id}` |

Money moves in two steps whenever the bank is involved: first it is reserved inside the ledger, then the bank account
changes only when the bank confirms. Between the two steps the money sits in an in-transit account, so it can be
neither spent twice nor lost.

## 8. States

The diagrams are in [the system design](04-system-design.md).

| Aggregate | States |
|---|---|
| Payment | `AWAITING_PAYMENT`, `HELD`, `RELEASED`, `REFUNDING`, `REFUNDED`, `EXPIRED` |
| Payout | `REQUESTED`, `DECLINED`, `RESERVED`, `SUBMITTED`, `UNKNOWN`, `SETTLED`, `RETURNED` |
| Refund | `RESERVED`, `SUBMITTED`, `UNKNOWN`, `SETTLED`, `RETURNED` |
| Bank credit | `RECEIVED`, `MATCHED`, `UNMATCHED` |
| Statement | `RECEIVED`, `MATCHING`, `RECONCILED`, `HAS_BREAKS` |
| Break | `OPEN`, `RESOLVED` |
| Delivery | `PENDING`, `DELIVERED`, `RETRYING`, `DEAD` |

## 9. Value objects

| Value object | Rule |
|---|---|
| `Money` | A whole number of minor units and a currency code. No fractions, no floating point. Adding two currencies is an error. |
| `MarketplaceId`, `SellerId`, `PaymentId`, `PayoutId`, `AccountId`, `EntryId` | Opaque identifiers. Never reused, never guessed from each other. |
| `IdempotencyKey` | Text chosen by the caller, unique within its scope. |
| `BankReference` | The bank's own identifier for a movement. The join key for reconciliation. |
| `VirtualAccountNumber` | A fixed prefix owned by Atlas plus a number Atlas assigns. |

## 10. Events that cross contexts

| Event | Published by | Consumed by | Reaches a marketplace as |
|---|---|---|---|
| `EntryPosted` | Ledger | Reconciliation | |
| `PaymentCreated` | Payments | | |
| `PaymentHeld` | Payments | Notifications | `payment.held` |
| `PaymentReleased` | Payments | Notifications | `payment.released` |
| `PaymentRefunded` | Payments | Notifications | `payment.refunded` |
| `RefundReturned` | Payments | Operator attention queue | |
| `PaymentExpired` | Payments | Notifications | `payment.expired` |
| `BankCreditUnmatched` | Payments | Operator attention queue | |
| `PayoutDeclined` | Payments | Notifications | `payout.declined` |
| `PayoutSettled` | Payments | Notifications | `payout.settled` |
| `PayoutReturned` | Payments | Notifications | `payout.returned` |
| `PayoutOutcomeUnknown` | Payments | Operator attention queue | |
| `RefundOutcomeUnknown` | Payments | Operator attention queue | |
| `PayoutDestinationChanged` | Payments | Notifications | `seller.payout_destination_changed` |
| `BreakOpened`, `BreakResolved` | Reconciliation | Operator attention queue | |
