# Domain model

> Status: design. Nothing described here is built yet.

This document fixes the language and the boundaries. The words in the glossary are the names used in code, APIs,
events and the console.

## 1. How it was derived

The model is laid out events first, the way an event-storming session orders them, for the journeys in
[the scope](01-scope.md): list what happens, in order, in the past tense; mark who or what caused it; then draw lines
where the language changes. Not every event below crosses a context.
[Section 10](#10-events-that-cross-contexts) lists those that do.

**Taking and holding a payment (J2)**

`PaymentCreated` → the buyer transfers → `BankCreditReceived` → `PaymentHeld`
- or `BankCreditUnmatched`, when the amount, the timing or the virtual account is wrong. `BankCreditClosed` follows
  when the credit leaves `UNMATCHED`
- or `PaymentExpired`, when no money arrives in time
- after `PaymentHeld`, `PaymentHoldReversed`, when the bank's statement does not show the money and the pay-in is
  reversed

**Releasing or refunding (J3, J4)**

`PaymentHeld` → `PaymentReleased`

`PaymentHeld` → `RefundStarted` → `PaymentRefunded`
- or `RefundReturned`, when the bank cannot send the money back
- or `RefundOutcomeUnknown`, when the bank does not answer; it later becomes refunded or returned
- a statement can correct the outcome: `RefundReturned` is followed once by `PaymentRefunded`, or the reverse

**Paying out (J5)**

`PayoutRequested` → `PayoutReserved` → `PayoutSubmitted` → `PayoutSettled`
- or `PayoutDeclined`, when the available balance is too low and nothing moves
- or `PayoutReturned`, when the bank rejects the transfer and the money goes back to the seller
- or `PayoutOutcomeUnknown`, when the bank does not answer; it later becomes settled or returned
- a statement can correct the outcome: a returned payout can become settled once (`PayoutReturned`, then
  `PayoutSettled`), and a settled payout can become returned once

`PayoutDestinationChanged`, when a seller's bank account is replaced.

**When the bank says something unexpected**

- `BankDebitUnmatched`, when a statement shows money leaving the bank account and no instruction can take it.
  `BankDebitClosed` follows when the debit is offset
- `BankStatusContradicted`, when a status notification or an enquiry answer names no bank instruction Atlas knows, or
  disagrees with a final state
- `BankCreditContradicted`, the first time a credit notification repeats a known bank reference with another amount or
  virtual account. The first record stands

**Reconciling (J6)**

`StatementReceived` → `StatementLineMatched`, many times → `StatementReconciled`
- or `StatementRejected`, when the file cannot be trusted or its balances do not add up
- or `BreakOpened` → `BreakResolved`

**Underneath all of them**

`EntryPosted`: every movement of money is one journal entry in the ledger.

## 2. Bounded contexts

| Context | Kind | What it is responsible for | What it must not know | Service |
|---|---|---|---|---|
| **Ledger** | Core | Accounts, journal entries, balances. Guards promises I1 to I4 ([the promises](00-problem.md#the-promises)). | Payments, sellers, banks. It sees only accounts and entries. | `ledger` (Java) |
| **Payments** | Core | The life of a payment, a refund and a payout. Talks to the bank. Decides which entries to post. | How balances are stored or locked. | `payments` (Java) |
| **Reconciliation** | Supporting | Statements, matching, breaks and their resolution. Guards I7. | Why an entry was posted. | `recon` (Go) |
| **Notifications** | Generic | Webhook endpoints and deliveries. | What an event means. | `webhook-dispatcher` (Go) |
| **Tenancy and Access** | Supporting | Marketplaces and their state, sellers, API keys, which marketplace each staff member belongs to, the audit trail. The public API. Guards I8 at the edge. It does not own sign-in: the identity provider, an external service, does. | Money. | `edge-api` (Go) |
| **Bank** | External | The real account, transfers and statements. | Anything about Atlas. | `bank-sim` (Go), simulated |

## 3. Context map

```mermaid
flowchart LR
    MKT["Marketplace systems<br/>external"]
    BANK["Bank<br/>external, simulated"]
    IDP["Identity provider<br/>sign-in"]

    subgraph ATLAS["Atlas"]
        TA["Tenancy and Access<br/>supporting"]
        PAY["Payments<br/>core"]
        LED["Ledger<br/>core"]
        REC["Reconciliation<br/>supporting"]
        NOTI["Notifications<br/>generic"]
    end

    MKT -->|"REST: open host service"| TA
    TA -->|"checks console tokens"| IDP
    TA -->|"commands: customer to supplier"| PAY
    PAY -->|"post entry: customer to supplier"| LED
    PAY <-->|"anti-corruption layer"| BANK
    BANK -.->|"statement file: anti-corruption layer"| REC
    LED -.->|"EntryPosted: published language"| REC
    REC -->|"reads entries"| LED
    REC -->|"asks: INGEST, REVERSE, WRITE_OFF"| PAY
    PAY -.->|"payment and payout events: published language"| NOTI
    NOTI -->|"signed webhooks"| MKT
```

Solid arrows are calls. Dotted arrows are events or files.

- **The identity provider owns sign-in.** It is the service that holds console users' passwords and second factors
  and issues their tokens. Atlas stores none of those, and checks what a token asserts
  ([ADR-0022](adr/0022-console-sign-in-with-a-second-factor.md)).
- **Payments is a customer of Ledger.** Ledger offers a small, stable service: post an entry, read a balance. Payments
  decides what to post; Ledger decides whether it may be posted.
- **Only Payments turns a bank fact into an entry.** A bank fact is a movement of money that the bank reports.
  Reconciliation posts nothing. It asks Payments to replay a bank fact from a statement line (`INGEST`), to reverse a
  posted movement that the bank never made (`REVERSE`, the call `ReverseBankMovement`) or to write off a difference
  (`WRITE_OFF`, the call `WriteOffBankMovement`). It also reads from Payments the totals of open unmatched credits and
  debits. It only reads from the Ledger: entries (`ListEntries`) and the `SUSPENSE` balance (`GetBalance`).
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
| Operator | A person at Atlas who uses the operator console. | Tenancy and Access |
| Marketplace staff | People who work for a marketplace and use its console. | Tenancy and Access |
| Staff binding | The record that ties one person to one marketplace with one marketplace role. | Tenancy and Access |
| Access log | What a `marketplace_admin` reads in the console about their marketplace's own access changes (API keys, staff, webhook endpoints, suspensions): who and when. It is read from the audit trail (`GET /v1/audit`). | Tenancy and Access |
| Console user | An operator or a member of marketplace staff, signed in to a console. | Tenancy and Access |
| Second factor | A second proof at sign-in, besides the password: a passkey or a one-time code. Every console sign-in needs one. | Tenancy and Access |
| Step-up | Signing in again, with the second factor, before a sensitive action. The last sign-in must be at most 5 minutes old. | Tenancy and Access |
| API key | A key id and a signing secret, with which a marketplace's backend signs its requests. A marketplace admin creates it. The secret is shown once. | Tenancy and Access |
| Wallet | A seller's two balances: pending and available. | Payments |
| Payment | Money a buyer owes for one order, to be paid by bank transfer. Always a pay-in. | Payments |
| Virtual account | An account number given to one payment, so an incoming transfer can be matched to it. | Payments |
| Bank credit | An incoming transfer, as reported by the bank. | Payments |
| `unmatched_seq` | How many times a bank credit has entered `UNMATCHED`. It allows one assignment per stay. | Payments |
| Bank debit | An outgoing movement that a statement shows and that does not settle an instruction by the normal path or by a late settle. Atlas keeps a record of it. | Payments |
| Bank fact | A credit or a debit the bank reports: by notification, by transfer status or on a statement. | Payments |
| Unmatched debit | A debit on a statement that Atlas cannot apply to an instruction. A status notification or an enquiry answer never creates one. | Payments |
| Hold | The state of money that has arrived but still belongs to the order. | Payments |
| Release | Moving held money to the seller's available balance, minus the fee. | Payments |
| Fee | The marketplace's commission on a payment. | Payments |
| Refund | Sending one bank credit back to the account it came from. It belongs to a held payment or to an unmatched credit. | Payments |
| Payout | Sending available money to the seller's bank account. Always a pay-out. | Payments |
| Payout destination | The seller's bank account. | Payments |
| Bank instruction | A request Atlas sends to the bank to move money out. | Payments |
| Late settle | Settling a `RETURNED` payout or refund because a statement shows that the bank did pay it. | Payments |
| Settle reversal | Undoing the settle of a payout or refund because no statement shows the debit. The instruction becomes `RETURNED`. | Payments |
| Credit restore | The entry posted when a statement shows a credit after all. A `REVERSED` credit goes back to `UNMATCHED`. A credit whose pay-in was written off keeps its state: the entry cancels the write-off. | Payments |
| Debit restore | The entry posted when a statement shows a debit whose settle was written off. It cancels the write-off. | Payments |
| Answers of a reversal | `REVERSED`, `IN_PROGRESS`, `BUSY` or `CANNOT_REVERSE`: what Payments answers when asked to reverse a bank movement. Section 5 defines them. | Payments, Reconciliation |
| Offset | Closing an unmatched credit against an unmatched debit of the same amount. No ledger entry. A debit already cancelled by the write-off of a settle cannot be offset. | Payments |
| Claim | A mark saved on a payment, payout, refund, bank credit or bank debit while one saga step works on it. It holds what is needed to run the step again. A saga is a command carried out in several saved steps, across services. | Payments |
| Account | A named place in the ledger where value sits. Not a bank account. | Ledger |
| Journal entry | One balanced, immutable record of a movement of money. | Ledger |
| Posting | One line of a journal entry: an account, a side and an amount. | Ledger |
| Debit, credit | The two sides of a posting. | Ledger |
| Balance | The net of all postings on an account. | Ledger |
| Reversal | A journal entry that undoes an earlier one and points at it. Version 1 uses it for a pay-in reversal and a settle reversal: undoing a posting that the bank's statement does not show. | Ledger |
| Safeguarding account | The bank account that holds all customer money, and the ledger account that mirrors it. | Ledger, Reconciliation |
| Suspense | The ledger account for money whose owner Atlas does not yet know, for unmatched debits, and for differences named by a write-off. | Ledger |
| Shortfall | Atlas owes more than the bank holds. Unmatched credits can hide it in the suspense balance, so it is read from the suspense figures ([attention items](#attention-items)). | Ledger, Reconciliation |
| Surplus | The bank holds more than Atlas can give an owner. It is read from the same figures. | Ledger, Reconciliation |
| Trial balance | The list of all account balances. Debits must equal credits. | Ledger |
| Statement | The bank's record of one day on the safeguarding account. | Reconciliation |
| Statement line | One movement on a statement. | Reconciliation |
| Derived reference | The reference given to an extra line that repeats a bank reference: the bank reference, `#`, the statement date, `#`, the line number. | Reconciliation |
| Ledger net | The sum of the signed postings on the safeguarding account for one bank reference, corrections included. | Reconciliation |
| Expected net | The ledger net that a correction was decided on. The ledger posts the correction only if the net is still exactly that. | Ledger, Payments |
| Match | A statement line and a ledger net with the same bank reference (or derived reference) and the same signed amount. | Reconciliation |
| Break | A difference between the statement and the ledger that stays open until it is gone. | Reconciliation |
| Grace period | One statement. A ledger net missing from the statement of its value date may still appear on the next one. | Reconciliation |
| Write-off | An entry between the safeguarding account and suspense that makes the ledger's bank account agree with the bank. It always carries the bank reference of the movement it corrects. It never changes what a seller holds. Payments posts it when Reconciliation asks. | Reconciliation, Payments |
| Attention queue | The list of things an operator must look at. | Tenancy and Access |
| Webhook endpoint | A URL a marketplace registers to be told of events. | Notifications |
| Delivery | One event to be sent to one endpoint, with its attempts. | Notifications |
| Idempotency key | A caller-chosen name for one instruction. The same key always produces the same single effect. | All |
| Command log | The table (`command_log`) where a service records a command that creates no row of its own, so that a repeat applies nothing. | Payments, Tenancy and Access, Notifications, Reconciliation |

The five console roles. An operator can hold both `ops_agent` and `ops_admin`; each is granted on its own.

| Role | Held by | Allows |
|---|---|---|
| `ops_viewer` | An operator | Reading everything in the operator console |
| `ops_agent` | An operator | Reading, and the corrections: assign, return, offset, resolve a break, mark as not paid, close an attention item |
| `ops_admin` | An operator | Reading, and marketplace administration: create, set the fee rule, suspend and resume, bind staff when there is no `marketplace_admin`, unbind staff, revoke an API key, delete a webhook endpoint. Also `/dev/v1`, where it exists |
| `marketplace_viewer` | Marketplace staff | Reading their own marketplace |
| `marketplace_admin` | Marketplace staff | Reading, and API keys, staff, the access log, webhook endpoints, the test event, secret rotation and replay of deliveries |

Two more roles exist only in [internal tokens](03-architecture.md#32-synchronous-calls): `marketplace_api`, for a call
made with an API key, and `service`, for a call that a service starts itself.

- Staff, the access log and changes to webhook endpoints (register, delete, rotate a secret, send a test event) are
  console only. Every change among them needs step-up, except the test event.
- About webhooks, an API key may only list endpoints, list deliveries and replay a delivery.

Two words are easy to confuse and are kept apart everywhere: an **account** is in the ledger; a **bank account** is
at a bank.

## 5. Aggregates and invariants

An aggregate is a cluster of objects changed together, in one transaction, through one entry point.

### Ledger

| Aggregate | Holds | Invariants it guards |
|---|---|---|
| **Account** | Type, owner reference, currency, normal side, whether it may go negative, balance | The balance never breaks the account's limit (I3). The currency never changes. |
| **Journal entry** | Idempotency key, kind, reference, bank reference, postings, the entry it reverses, actor and reason for an operator's action | The rules below. |

The rules of a journal entry:

- It has at least two postings and at most 100.
- Debits equal credits (I1).
- It has one currency.
- Amounts are above zero. A posting of zero is left out.
- Every account in it belongs to the caller's marketplace or to the platform.
- It is never changed after it is written (I2).
- There is one entry per idempotency key (I5).
- An entry that touches `BANK_SAFEGUARDING` is a recording or a correction. Both carry a bank reference.
- A recording says the bank moved money: a pay-in, an unmatched credit, a settle, a late settle, an unmatched debit, a
  credit restore or a debit restore. The ledger accepts a recording only when the net of its bank reference is zero:
  nothing recorded yet, or a correction has undone it. Otherwise it refuses with `BANK_REFERENCE_ALREADY_RECORDED`.
- A correction undoes or adjusts a recording: a pay-in reversal, a settle reversal or a write-off. It carries the
  reference of the movement it corrects and the expected net. The ledger accepts it only when the net of that reference
  is exactly the expected net. Otherwise it refuses with `NET_CHANGED` (internal). Its own key makes it single-use.
- Neither of these two refusals is stored as the key's answer, because the net can change again.

Posting an entry writes the entry and updates every account it touches in a single database transaction. This is the
only way a balance changes. When an account's limit forbids an entry, the ledger records the refusal under the key
instead.

### Payments

| Aggregate | Holds | Invariants it guards |
|---|---|---|
| **Payment** | Marketplace, seller, order reference, amount, fee, virtual account, expiry, idempotency key, request hash, state, `release_attempt`, claim | Moves only along its state machine. The fee is fixed at creation, and fee plus seller share equals the amount (I6). Holds at most one bank credit at a time. Released or refunded at most once, unless a statement correction undoes the refund. A held payment goes back to awaiting payment only by a pay-in reversal. A refunded payment goes back to held only by a settle reversal. One payment per marketplace and idempotency key. `release_attempt` starts at 1; a release the ledger refuses leaves the payment `HELD`, clears the claim and adds one. Its refund has no route of its own: reading the payment returns the refund's id, state, amount and, when it was returned, its reason. |
| **Payout** | Marketplace, seller, amount, idempotency key, request hash, state, `bounced_credit_reference` (may be empty), claim | Refused if the seller has no destination. Money is reserved before the bank is asked. It can be marked as not paid (below). The destination is copied onto the bank instruction when the money is reserved. Becomes settled or returned once (I5), with the correction rule below. At most one bounced credit names it. One payout per marketplace and idempotency key. Its id is made from the command (section 9). |
| **Refund** | The bank credit it returns, the payment (none for an unmatched credit), amount, scope, idempotency key and request hash, state, claim | Returns one bank credit to the account it came from. Belongs to a held payment (asked for by the marketplace) or to an unmatched credit (asked for by an operator). The scope is the marketplace, or `platform:{operator subject}` for an operator's return; one command per scope and key. Its id is made from the command (section 9). Follows the same rules as a payout towards the bank, marking as not paid and the correction rule included. While it runs, its payment stays `REFUNDING` or its unmatched credit stays `RETURNING`. |
| **Bank instruction** | Kind (payout or refund), the payout or refund it serves, amount, a copy of the destination, attempts, `written_off_at` | Amount and destination never change after it is written. Every send and resend uses them, under one idempotency key: the payout id or the refund id. A settled status settles the instruction for this amount. A different amount on the statement becomes an `AMOUNT_MISMATCH` break. It can be marked as not paid (below). |
| **Bank credit** | Bank reference, virtual account, amount, sender account (stored encrypted), value time, marketplace (empty until matched), state, `unmatched_seq`, `written_off_at`, claim | One record per bank reference, however often the bank repeats itself (I5). Each time a credit is `UNMATCHED`, it takes exactly one of the four exits below. A matched credit stays `MATCHED` while its payment is refunded and becomes `RETURNED_TO_SENDER` when that refund settles. A reversed credit can be restored once, by a statement. |
| **Bank debit** | Bank reference (its identity), amount, value time, the bank instruction it names (may be empty), state, claim | Created only from a statement line, when the line does not settle an instruction by the normal path or by a late settle. One record per bank reference. It is saved as `RECEIVED` before its entry is posted. It becomes `UNMATCHED` in the same transaction that records `BankDebitUnmatched` for publishing. It leaves `UNMATCHED` only by an offset. |
| **Fee rule** | Rate in basis points, fixed amount, per marketplace | Rounds half up to the cent. A fee above the amount is never stored: the payment is refused at creation. A fee of zero and a fee equal to the amount are valid. A change applies to payments created after it. |

The value time is when the money moved, as the bank states it. Every bank status and every statement line carries it,
and settle entries use it.

**Final states and corrections.** This rule holds for payouts and refunds.

- `SETTLED` and `RETURNED` are final for commands, notifications and enquiries.
- A notification or an enquiry answer that contradicts a final state, or names no bank instruction Atlas knows, is not
  applied and not posted. It raises `BankStatusContradicted`.
- Only a statement can correct a final state, at most once in each direction.
  - A line shows the debit of a returned instruction: late settle.
  - No statement shows the debit of a settled instruction: settle reversal.
- A payout with a bounced credit assigned cannot have its settle reversed.

**Mark as not paid.** An operator can mark an instruction that is still `RESERVED`, `SUBMITTED` or `UNKNOWN` 24 hours
after its money was reserved. It then follows the normal return path and ends `RETURNED`.

- It needs a written reason and `bank_confirmed`: the operator states that the bank confirmed, outside the API, that
  the instruction was not paid and will not be. Without it the mark is refused with `VALIDATION_FAILED`. The audit
  trail records it.
- Declared limit: if the bank did pay, and the marketplace sends a new payout or refund after the mark, the same
  person is paid twice. Atlas's own retries cannot cause that; a wrong mark can.
- Declared limit: if the seller has spent any part of the returned money, the ledger refuses the late settle and the
  **whole** amount is a shortfall. For a refund, "spent" means the payment was released or refunded again.

**Write-off marks.**

- A write-off for a `MISSING_AT_BANK` break sets `written_off_at` on the row whose movement it was: the bank credit (a
  pay-in or an unmatched credit) or the bank instruction (a settle). A credit restore or a debit restore clears it.
- Written-off money never comes back to a place it can be spent from. A settle reversal that would return money to a
  payment or a credit whose own pay-in is marked written off, or is `REVERSED`, is refused with `CANNOT_REVERSE`. The
  write-off of that settle then cancels the first write-off in `SUSPENSE`.

**The four exits of an unmatched credit.**

| Exit | Rule | State afterwards |
|---|---|---|
| Assign to a payment | The payment is `AWAITING_PAYMENT` and the amounts are equal. | `MATCHED` |
| Assign to a seller | It names a payout that the bank sent back after it settled: `SETTLED`, of that seller, with an amount not smaller than the credit. A payout can be named once. Refused with `PAYOUT_NOT_SETTLED` otherwise. | `ASSIGNED_TO_SELLER` |
| Return to its sender | A refund sends the money back. | `RETURNING`, then `RETURNED_TO_SENDER` |
| Offset against an unmatched debit | Same amount, both `UNMATCHED`, a written reason. One Payments transaction. No ledger entry: suspense already holds plus and minus. | Credit and debit `OFFSET` |

**Claims.** A payment, payout, refund, bank credit or bank debit is claimed before a step posts for it. The claim
holds:

- the ledger key (`claim`) and the time (`claimed_at`);
- the whole posting request, as the exact bytes sent (`claim_request`: postings, bank reference, value time, expected
  net, actor, reason), with `claim_hash_version`, which says how its request hash is computed;
- what the save step needs and the ledger does not (`claim_context`: the payment, seller or debit named, the command's
  scope, key and hash, and the trace context).

Recovery sends `claim_request` unchanged.

### Reconciliation

| Aggregate | Holds | Invariants it guards |
|---|---|---|
| **Statement** | Bank account, statement date, opening and closing balance, lines, checksum, state | The statement rules below. |
| **Break** | Kind, amount, the line or the bank reference it concerns, state, resolution, operator, reason, request id, the exact request sent, the last refusal, the entry that closed it | The break rules below. |

The rules of a statement:

- There is at most one accepted statement per bank account and statement date.
- The same file delivered again is ignored. A different file for a date already taken is rejected and raises an item
  in the attention queue.
- A file whose signed trailer is missing or wrong is rejected.
- Proof 1 has two parts: opening balance plus lines equals closing balance, and the opening balance equals the
  previous statement's closing balance. If either fails the statement is `REJECTED`, with an attention item.
- A `REJECTED` statement does not take its date. A corrected file for that date is loaded as a new statement.
- Statements are processed in date order. A statement whose previous day has not been loaded waits in `RECEIVED`. The
  first statement must open at zero.
- Only the lines of a statement that has passed proof 1 and reached matching count. A line on a statement that is
  still `RECEIVED`, or on a `REJECTED` one, opens, closes and changes nothing. Statements become `RECONCILED` in
  date order.
- Proof 2 compares the closing balance with the ledger's bank balance, and every difference between them must be a
  timing difference or an open break. It is computed as of the statement: lines and postings after its date never
  count. [The system design](04-system-design.md) defines it.
- A statement is `RECONCILED` only when both proofs pass and it has no unresolved break (I7).

The rules of a break:

- States: `OPEN`, `RESOLVING`, `RESOLVED`.
- An operator's resolution is a request. It does not close the break by itself.
- The request first claims the break: it saves `RESOLVING` with the resolution, operator, reason and request id. This
  succeeds only if the break is `OPEN`, so two operators cannot both post for one break. Then Reconciliation makes the
  call.
- A refusal puts the break back to `OPEN` and records the refusal. Two cases are different, and the break stays
  `RESOLVING`: an `INGEST` whose rows are claimed by another step is answered `BUSY`, and the line is sent again; a
  `REVERSE` or `WRITE_OFF` answered `IN_PROGRESS` is asked again.
- There is at most one open (not `RESOLVED`) break per bank reference. A derived reference counts as its own.
- An open break's kind follows the current difference. The break becomes `RESOLVED` when the difference is gone, by
  itself if a late posting removes it. A `RESOLVING` break does not close or change kind until its call has answered.
- A break `RESOLVING` for more than 60 seconds is tried again with the same keys. After 5 minutes an alert fires.
- A resolved break records the resolution, the operator, the reason and the entry that closed it, where there are any.

| Break kind | Meaning | Resolutions allowed |
|---|---|---|
| `MISSING_IN_LEDGER` | A line whose bank reference has no ledger posting, or a ledger net of zero. | `INGEST` |
| `MISSING_AT_BANK` | A ledger net that is not zero, with no line, after the grace period. | `REVERSE`. `WRITE_OFF` only after a recorded `CANNOT_REVERSE`. |
| `AMOUNT_MISMATCH` | A line and a ledger net that is not zero, with different amounts. | `WRITE_OFF` |
| `DUPLICATE_LINE` | A bank reference on more than one line, on one statement or on two. | `INGEST` |
| `BALANCE_DIFFERENCE` | Proof 2 leaves a remainder. | None. |

- `INGEST` sends the line to Payments, which always ends in exactly one entry. For a duplicate line it sends the extra
  line under its derived reference.
- If the instruction settles for another amount than the line, the open break changes its kind to `AMOUNT_MISMATCH`.
  No second break opens.
- `REVERSE` asks Payments to undo a posting the bank never made. The answers are below.
- `WRITE_OFF` asks Payments to post one entry that leaves a named difference in suspense. The request carries the
  signed amount and the expected net. On `NET_CHANGED` the break goes back to `OPEN` and the reference is evaluated
  again.
- For a `MISSING_AT_BANK` break, Payments first claims the rows of the reference and checks again that the movement
  cannot be reversed. If it can, it answers `CAN_REVERSE` and posts nothing. The break goes back to `OPEN`, and its
  recorded `CANNOT_REVERSE` is cleared.
- `WRITE_OFF` can also be answered `BUSY` (a row is claimed or in a passing state) or `IN_PROGRESS` (this same request
  holds the claim).
- A `BALANCE_DIFFERENCE` can only come from a defect, in the bank's file or in Atlas. No entry resolves it. It stays
  open, an alert fires, and the statement cannot become `RECONCILED`. It closes only when the remainder is gone.

The four answers to `REVERSE`:

| Answer | When | The break |
|---|---|---|
| `REVERSED` | The reversal entry for this reference exists, posted now or by an earlier call. | Closes on the `EntryPosted`. |
| `IN_PROGRESS` | This same request holds the claim. | Stays `RESOLVING`. Recovery asks again. |
| `BUSY` | Another step holds a claim on a row it needs, or the row is in a state that ends by itself: payment `REFUNDING`, credit `RECEIVED` or `RETURNING`, an instruction that is not final. | Back to `OPEN`, "busy" recorded. `WRITE_OFF` is not unlocked. An `ops_agent` tries again later. |
| `CANNOT_REVERSE` | The money is in a final place: payment `RELEASED` or `REFUNDED`; credit `RETURNED_TO_SENDER`, `ASSIGNED_TO_SELLER` or `OFFSET`; payout `SETTLED` with a bounced credit assigned; a settle whose instruction a bank debit names; written-off money (above). | Back to `OPEN`, refusal recorded. `WRITE_OFF` is unlocked. |

- The call is idempotent by the break's request id, through the command log. A repeat after success answers
  `REVERSED`, never `CANNOT_REVERSE`.
- A claim is never a reason for `CANNOT_REVERSE`.

### Notifications

| Aggregate | Holds | Invariants it guards |
|---|---|---|
| **Webhook endpoint** | Marketplace, URL, subscribed event types, a reference to its signing secret | The URL points outside Atlas's own network. |
| **Delivery** | Event, endpoint, state, attempts, next attempt time | One delivery per event and endpoint. Attempts stop at the limit. |

### Tenancy and Access

| Aggregate | Holds | Invariants it guards |
|---|---|---|
| **Marketplace** | Name, state (`PENDING`, `ACTIVE` or `SUSPENDED`) | An `ops_admin` creates it, suspends it with a written reason and resumes it. It becomes `ACTIVE` only after its three ledger accounts are opened and its fee rule is stored. It has at most five active API keys. |
| **API key** | Marketplace, key id, signing secret, name, idempotency key, request hash, created by, created at, last used at, revoked at | It belongs to exactly one marketplace. The secret is stored encrypted and shown once. Only a `marketplace_admin` creates one. An operator's own session can never create or read one; an `ops_admin` can revoke one. Unique on marketplace and idempotency key: a repeated creation returns the key without its secret. |
| **Staff binding** | Subject (the person's identifier at the identity provider), marketplace, role, who bound it, when | The rules below. |
| **Seller** | Marketplace, display name, state (`PENDING` or `ACTIVE`) | It becomes `ACTIVE` when its wallet is stored. A payment for a `PENDING` seller is refused. A seller belongs to exactly one marketplace, for ever (I8). Sellers are refused until the marketplace is `ACTIVE`. |

The rules of a staff binding:

- A `marketplace_admin` binds and unbinds the staff of their own marketplace, with step-up. They cannot unbind its last
  `marketplace_admin` (`INVALID_STATE`).
- An `ops_admin` may bind only when the marketplace has no `marketplace_admin`: the first one, or recovery after the
  last one left. Otherwise `INVALID_STATE`. An `ops_admin` may unbind anyone, with a reason.
- A binding is only inserted, never changed. A subject already bound anywhere is refused with
  `SUBJECT_ALREADY_BOUND`. Only the two marketplace roles can be bound. A removal must name a binding of that
  marketplace.
- One person serves one marketplace. There is no invitation flow, so a binding typed for the wrong person gives that
  person access. Both are declared limits.
- Unbinding takes effect at once, because `edge-api` reads the binding on every request. The console then lists the API
  keys that person created and the webhook endpoints whose secret they saw, and asks for them to be revoked or rotated.
- The audit trail records every binding and unbinding.
- An operator is never marketplace staff: a token with an operator role is refused on the marketplace API, whatever is
  bound to its subject.
- Atlas does not ask the identity provider whether a subject exists. A binding to a subject nobody holds gives nobody
  access.

While a marketplace is `SUSPENDED`:

- `edge-api` refuses commands from its API keys and its console with `MARKETPLACE_SUSPENDED`. Reads still work.
- Money already moving is not stopped. Bank credits are still recorded and held, and reserved instructions run to
  their end. Webhooks still go out, and operators can still correct.
- The suspension takes effect within 60 seconds, the life of the key cache in `edge-api`.

Version 1 does not close a marketplace.

## 6. The chart of accounts

Every account is in Singapore dollars. Assets are debit-normal; what Atlas owes is credit-normal.

| Account type | Normal side | One per | May go below zero | Purpose |
|---|---|---|---|---|
| `BANK_SAFEGUARDING` | Debit | Platform | Yes, unchecked | Mirrors the bank account. The hot account. |
| `SELLER_PENDING` | Credit | Seller | No | Held money that still belongs to orders. |
| `SELLER_AVAILABLE` | Credit | Seller | No | Money the seller can withdraw. |
| `MARKETPLACE_FEES` | Credit | Marketplace | No | Fees the marketplace has earned. |
| `PAYOUTS_IN_TRANSIT` | Credit | Marketplace | No | Reserved for payouts the bank has not confirmed. |
| `REFUNDS_IN_TRANSIT` | Credit | Marketplace, plus one for the platform | No | Reserved for refunds the bank has not confirmed. |
| `SUSPENSE` | Credit | Platform | Yes, alerted | Money whose owner is not yet known (unmatched credits), unmatched debits, and differences named by a write-off. Below zero is always a shortfall, but a shortfall can also hide above zero ([attention items](#attention-items)). |

When each account is opened:

| Moment | Accounts |
|---|---|
| The ledger's first migration | `BANK_SAFEGUARDING`, `SUSPENSE`, the platform's `REFUNDS_IN_TRANSIT` |
| Marketplace registration | The marketplace's `MARKETPLACE_FEES`, `PAYOUTS_IN_TRANSIT`, `REFUNDS_IN_TRANSIT` |
| Seller onboarding | The seller's `SELLER_PENDING`, `SELLER_AVAILABLE` |

Promise I4 in these terms: the balance of `BANK_SAFEGUARDING` equals the sum of all the others.

## 7. Journal entry recipes

The example is a payment of 100.00 with a fee of 3.00, and a payout of 50.00. A row without amounts moves the amount
of the credit, debit, refund or difference concerned, on both sides.

| Business event | Debit | Credit | Idempotency key |
|---|---|---|---|
| Bank credit matched to a payment | `BANK_SAFEGUARDING` 100.00 | `SELLER_PENDING` 100.00 | `payin:{bank reference}` |
| Bank credit not matched | `BANK_SAFEGUARDING` | `SUSPENSE` | `unmatched:{bank reference}` |
| Bank debit not matched | `SUSPENSE` | `BANK_SAFEGUARDING` | `unmatched-debit:{bank reference}` |
| Operator assigns suspense to a payment | `SUSPENSE` | `SELLER_PENDING` | `suspense-assign:{bank reference}:{unmatched_seq}` |
| Operator assigns suspense to a seller | `SUSPENSE` | `SELLER_AVAILABLE` | `suspense-assign:{bank reference}:{unmatched_seq}` |
| Payment released | `SELLER_PENDING` 100.00 | `SELLER_AVAILABLE` 97.00, `MARKETPLACE_FEES` 3.00 | `release:{payment id}:{n}` |
| Refund of a held payment started | `SELLER_PENDING` 100.00 | `REFUNDS_IN_TRANSIT` (marketplace) 100.00 | `refund-reserve:{refund id}` |
| Return of an unmatched credit started | `SUSPENSE` | `REFUNDS_IN_TRANSIT` (platform) | `refund-reserve:{refund id}` |
| Refund settled by the bank | `REFUNDS_IN_TRANSIT` | `BANK_SAFEGUARDING` | `refund-settle:{refund id}` |
| Refund returned: rejected by the bank, or marked as not paid | `REFUNDS_IN_TRANSIT` | Where it came from: `SELLER_PENDING` or `SUSPENSE` | `refund-return:{refund id}` |
| Payout reserved | `SELLER_AVAILABLE` 50.00 | `PAYOUTS_IN_TRANSIT` 50.00 | `payout-reserve:{payout id}` |
| Payout settled by the bank | `PAYOUTS_IN_TRANSIT` 50.00 | `BANK_SAFEGUARDING` 50.00 | `payout-settle:{payout id}` |
| Payout returned: rejected by the bank, or marked as not paid | `PAYOUTS_IN_TRANSIT` 50.00 | `SELLER_AVAILABLE` 50.00 | `payout-return:{payout id}` |
| Late settle of a payout | `SELLER_AVAILABLE` 50.00 | `BANK_SAFEGUARDING` 50.00 | `payout-late-settle:{payout id}` |
| Late settle of a payment's refund | `SELLER_PENDING` 100.00 | `BANK_SAFEGUARDING` 100.00 | `refund-late-settle:{refund id}` |
| Late settle of a credit's return, when the credit is `UNMATCHED` with the refund's amount | `SUSPENSE` | `BANK_SAFEGUARDING` | `refund-late-settle:{refund id}` |
| Pay-in reversed, payment still held | `SELLER_PENDING` 100.00 | `BANK_SAFEGUARDING` 100.00 | `payin-reverse:{bank reference}` |
| Pay-in reversed, credit unmatched | `SUSPENSE` | `BANK_SAFEGUARDING` | `payin-reverse:{bank reference}` |
| Credit restore: a line arrives for a credit that was reversed or written off | `BANK_SAFEGUARDING` | `SUSPENSE` | `credit-restore:{bank reference}` |
| Debit restore: a line arrives for a settle that was written off | `SUSPENSE` | `BANK_SAFEGUARDING` | `debit-restore:{bank reference}` |
| Settle of a payout reversed | `BANK_SAFEGUARDING` 50.00 | `SELLER_AVAILABLE` 50.00 | `settle-reverse:{bank reference}` |
| Settle of a payment's refund reversed | `BANK_SAFEGUARDING` 100.00 | `SELLER_PENDING` 100.00 | `settle-reverse:{bank reference}` |
| Settle of a credit's return reversed | `BANK_SAFEGUARDING` | `SUSPENSE` | `settle-reverse:{bank reference}` |
| Write-off, posted by Payments at Reconciliation's request | `BANK_SAFEGUARDING` or `SUSPENSE` | `SUSPENSE` or `BANK_SAFEGUARDING` | `recon-writeoff:{break id}` |

- Every business event that moves money in the ledger maps to exactly one entry. An offset posts nothing.
- A posting of zero is left out. A release with a fee of zero has two postings. A release with a fee equal to the
  amount has no posting for the seller.
- Every entry that touches `BANK_SAFEGUARDING` carries a bank reference, with no exception.
- `{n}` is the payment's `release_attempt`. Only one release can ever post: after it the payment is `RELEASED`.
- A late settle happens only if its source can still pay: the seller has the money, or the payment is still `HELD`, or
  the credit is still `UNMATCHED` with the refund's amount.
- A late settle of a payment's refund also needs the refund's bank credit to be the one the payment is matched to now,
  and that credit to be `MATCHED`.
- If another step holds a claim on a row a late settle needs, the line waits and is tried again. It becomes an
  unmatched debit only when a condition is truly not met or the ledger refuses.
- A settle is not reversed while a bank debit names its instruction: the answer is `CANNOT_REVERSE`. The write-off of
  the settle then cancels the unmatched debit's amount in `SUSPENSE`.
- A stored answer for a key never changes. It is an entry, or a refusal because an account's limit forbids the entry,
  and a repeat gets the same one. A declined payout stays declined under its payout id, even if money arrives later.

Money going out through the bank moves in two steps: first it is reserved inside the ledger, then the bank account
changes only when the bank confirms. Between the two steps the money sits in an in-transit account, so it can be
neither spent twice nor lost. A late settle and a settle reversal correct the second step. They move money straight
between its source and the bank account.

## 8. States

The diagrams are in [the system design](04-system-design.md).

| Aggregate | States |
|---|---|
| Marketplace | `PENDING`, `ACTIVE`, `SUSPENDED` |
| Payment | `AWAITING_PAYMENT`, `HELD`, `RELEASED`, `REFUNDING`, `REFUNDED`, `EXPIRED` |
| Payout | `REQUESTED`, `DECLINED`, `RESERVED`, `SUBMITTED`, `UNKNOWN`, `SETTLED`, `RETURNED` |
| Refund | `REQUESTED`, `RESERVED`, `SUBMITTED`, `UNKNOWN`, `SETTLED`, `RETURNED` |
| Bank credit | `RECEIVED`, `MATCHED`, `UNMATCHED`, `ASSIGNED_TO_SELLER`, `RETURNING`, `RETURNED_TO_SENDER`, `REVERSED`, `OFFSET` |
| Bank debit | `RECEIVED`, `UNMATCHED`, `OFFSET` |
| Statement | `RECEIVED`, `REJECTED`, `MATCHING`, `HAS_BREAKS`, `RECONCILED` |
| Break | `OPEN`, `RESOLVING`, `RESOLVED` |
| Delivery | `PENDING`, `DELIVERED`, `RETRYING`, `DEAD` |

A bank instruction has the states of its payout or refund, from `RESERVED` on:

- `RESERVED`: sent. Accepted: `SUBMITTED`. A final answer: `SETTLED` or `RETURNED`. A timeout or a 5xx: `UNKNOWN`. A
  429: it stays `RESERVED`.
- `SUBMITTED` with no final status for 15 minutes: `UNKNOWN`, announced.
- `UNKNOWN`: Atlas makes an enquiry, and only in this state. Settled or rejected: final. "Not found": `RESERVED`, and
  it is sent again with the same key. "In progress": `SUBMITTED`, and the 15 minutes start again, with no second
  announcement. A 4xx other than "not found" and 429: it stays `UNKNOWN`, announced with `ENQUIRY_REJECTED`.

Other rules:

- A final state is reopened only by the corrections listed here.
- A marketplace goes from `PENDING` to `ACTIVE`. Suspend moves it to `SUSPENDED`, and resume moves it back to
  `ACTIVE`.
- Payout and refund: `SETTLED` and `RETURNED` are final for commands, notifications and enquiries. A statement can move
  `RETURNED` to `SETTLED` once (the statement shows the debit) and `SETTLED` to `RETURNED` once (no statement shows the
  debit).
- `EXPIRED` is final. A credit for an expired payment stays unmatched, and an operator chooses its exit: usually a
  return to its sender.
- A payment goes from `HELD` back to `AWAITING_PAYMENT` only by a pay-in reversal. It goes from `REFUNDED` back to
  `HELD` only by a settle reversal. A late settle of its refund moves it from `HELD` to `REFUNDED`.
- When the bank rejects the return of an unmatched credit, the credit goes back to `UNMATCHED`. A late settle of that
  return moves it to `RETURNED_TO_SENDER`.
- A settle reversal moves a credit from `RETURNED_TO_SENDER` back to `MATCHED` or `UNMATCHED`.
- A credit restore moves a `REVERSED` credit to `UNMATCHED`, with its payment link cleared. The credit takes the
  line's amount. For a credit in any other state it changes no state.
- `ASSIGNED_TO_SELLER`, `OFFSET`, `REJECTED` and a break's `RESOLVED` are final.

## 9. Value objects

| Value object | Rule |
|---|---|
| `Money` | A whole number of minor units and a currency code. No fractions, no floating point. Adding two currencies is an error. |
| `MarketplaceId`, `SellerId`, `PaymentId`, `RefundId`, `PayoutId`, `AccountId`, `EntryId`, `StatementId`, `BreakId` | Opaque identifiers. Never reused. Time-ordered, except payout and refund ids (below). Nothing relies on their order. |
| `IdempotencyKey` | Text chosen by the caller, unique within its scope: a marketplace or an operator. In a command row, an operator's command has the scope `platform:{operator subject}`. |
| `BankReference` | The bank's own identifier for a movement, expected to be unique for ever. The join key for reconciliation. An extra line that repeats one gets a derived reference: the bank reference, `#`, the statement date, `#`, the line number. |
| `VirtualAccountNumber` | A fixed prefix owned by Atlas plus a number Atlas assigns. |

**Ids made from the command.** A payout id and a refund id are name-based UUIDs (version 5), made from the scope and
the idempotency key of the command that created them. Payouts and refunds use separate namespaces, so the same key
gives them different ids. A payout whose row was lost and is asked for again with the same
key is therefore the same instruction to the bank.

**Command log.** A command that creates no row of its own is still idempotent.

- `payments`, `edge`, `webhooks` and `recon` each have a `command_log` table: scope, idempotency key, request hash,
  result, created at.
- The row is written in the transaction that applies the command. A repeat returns the stored result and applies
  nothing.
- The request hash, here and in every other command row, covers the method, the path with its query, and the body.
- A row is kept 90 days. A repeat after that is a new command. This is a declared limit.

## 10. Events that cross contexts

| Event | Published by | Consumed by | Reaches a marketplace as |
|---|---|---|---|
| `EntryPosted` | Ledger | Reconciliation | |
| `PaymentCreated` | Payments | | |
| `PaymentHeld` | Payments | Notifications | `payment.held` |
| `PaymentHoldReversed` | Payments | Notifications, attention queue | `payment.hold_reversed` |
| `PaymentReleased` | Payments | Notifications | `payment.released` |
| `RefundStarted` | Payments | Notifications | `payment.refund_started` |
| `PaymentRefunded` | Payments | Notifications, attention queue | `payment.refunded` |
| `RefundReturned` | Payments | Notifications, attention queue | `payment.refund_returned`, with a `reason` |
| `PaymentExpired` | Payments | Notifications | `payment.expired` |
| `BankCreditUnmatched` | Payments | Attention queue | |
| `BankCreditClosed` | Payments | Attention queue | |
| `BankDebitUnmatched` | Payments | Attention queue | |
| `BankDebitClosed` | Payments | Attention queue | |
| `BankStatusContradicted` | Payments | Attention queue | |
| `BankCreditContradicted` | Payments | Attention queue | Once per bank reference. |
| `PayoutDeclined` | Payments | Notifications | `payout.declined` |
| `PayoutSettled` | Payments | Notifications, attention queue | `payout.settled` |
| `PayoutReturned` | Payments | Notifications, attention queue | `payout.returned`, with a `reason` |
| `PayoutOutcomeUnknown` | Payments | Attention queue | Carries a reason: no answer for 15 minutes, an enquiry the bank rejected, or `NOT_FINAL_AFTER_24_HOURS`. |
| `RefundOutcomeUnknown` | Payments | Attention queue | Carries a reason: no answer for 15 minutes, an enquiry the bank rejected, or `NOT_FINAL_AFTER_24_HOURS`. |
| `PayoutDestinationChanged` | Payments | Notifications | `seller.payout_destination_changed` |
| `StatementRejected`, `BreakOpened`, `BreakResolved` | Reconciliation | Attention queue | |

- `PayoutReturned` and `RefundReturned` carry a `reason`: `REJECTED_BY_BANK`, `MARKED_NOT_PAID` or `SETTLE_REVERSED`.
- `NOT_FINAL_AFTER_24_HOURS`: an instruction is still `RESERVED`, `SUBMITTED` or `UNKNOWN` 24 hours after its money was
  reserved. It is published only if no unknown outcome was already announced for that instruction.
- Every event carries `aggregate_version`, a counter on the aggregate's row that grows with each state change. A
  consumer that keeps state per aggregate (the attention queue, `recon`) ignores an event older than the one it has
  applied.
- A statement can correct `PayoutSettled` or `PayoutReturned` once, by the other one. The same holds for
  `PaymentRefunded` and `RefundReturned`. A marketplace can see `payout.returned` followed once by `payout.settled`.
- `BankCreditUnmatched` is published every time a credit enters `UNMATCHED`: the first time, after a rejected return,
  after a credit restore and after the settle of its return is reversed. `BankCreditClosed` is published every time it
  leaves `UNMATCHED`: assigned, returning, reversed, offset, or returned to its sender by a late settle. It is published
  again when the return of a credit settles. `BankDebitClosed` means the debit was offset.
- The topic key for `payments.events.v1` is the id of the aggregate the event is about: payment id, payout id or
  seller id. A payment's refund events use the payment id.
- Events about the return of a credit, the bank credit and bank debit events, and `BankStatusContradicted` use the bank
  reference.
- The return of an unmatched credit belongs to no marketplace, so no marketplace is told of it.
- Version 1 publishes no event for a suspension, a resumption or an API key change. They are in the audit trail and on
  the console.

### Attention items

An attention item has a kind and a reference. It closes by an event, or by an operator with a reason.

| Kind | Opened by | Closed by |
|---|---|---|
| Unmatched credit | `BankCreditUnmatched` | `BankCreditClosed` |
| Unmatched debit | `BankDebitUnmatched` | `BankDebitClosed`, or an operator |
| Unknown outcome | `PayoutOutcomeUnknown`, `RefundOutcomeUnknown` | The event that ends it: `PayoutSettled`, `PayoutReturned`, `PaymentRefunded`, `RefundReturned`, `BankCreditClosed` |
| Returned refund | `RefundReturned` | An operator |
| Hold reversed | `PaymentHoldReversed` | An operator |
| Contradicted status | `BankStatusContradicted` | An operator |
| Contradicted credit | `BankCreditContradicted` | An operator |
| Rejected statement | `StatementRejected` | An operator |
| Break | `BreakOpened` | `BreakResolved` |

For the return of a credit, the `BankCreditClosed` published when the return settles closes its "Unknown outcome"
item.

An alert also fires on any instruction that is not final after 24 hours.

A shortfall or surplus has no item of its own, and the suspense balance alone does not show it. `recon` exposes three
figures: the total of open unmatched credits, the total of open unmatched debits, and the net of write-offs not
cancelled by a restore.

- `SUSPENSE` must equal the credits minus the debits plus the write-off net. A difference is a defect and alerts at
  once.
- An alert fires when an unmatched debit has been open for 24 hours, unless the write-off of a settle cancelled it,
  and whenever the write-off net changes.
- The alerts on the `SUSPENSE` balance stay.
