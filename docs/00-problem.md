# The problem

## In one paragraph

An online marketplace takes money from a buyer before the seller has delivered. Until the order completes, someone
has to hold that money safely, know at every moment whose it is, release it at the right time, and pay it out to the
seller's bank. Atlas is that someone: a wallet and payout platform that marketplaces integrate through an API.

Atlas is a demonstration system. It moves no real money and talks to a simulated bank.

## Who is involved

| Actor | Role | How they reach Atlas |
|---|---|---|
| Marketplace | The customer of Atlas, and a tenant. Runs a shop front where buyers and sellers meet. | Its backend calls the Atlas API and receives webhooks. Its staff use the console. |
| Seller | Sells on a marketplace and has a wallet in Atlas. | Through the marketplace's own app. A seller never logs in to Atlas. |
| Buyer | Pays for an order by bank transfer. | Never. The buyer only talks to their own bank. |
| Operator | Atlas staff who watch the money and fix what the system cannot fix alone. | The operator console. |
| Bank | Holds the real money in one safeguarding account. Issues virtual account numbers, reports incoming transfers, sends outgoing transfers and produces a daily statement. | A bank API in both directions, and a statement file. Simulated. |

## What Atlas does

1. **Takes a payment.** The marketplace asks for a payment for an order. Atlas answers with a virtual account number.
   The buyer transfers the money to it, and the bank tells Atlas.
2. **Holds it.** The money sits in the seller's pending balance. It belongs to the order, not yet to the seller.
3. **Releases it.** When the marketplace confirms delivery, the money moves to the seller's available balance, minus
   the marketplace's fee.
4. **Refunds it.** If the order is cancelled before release, the full amount goes back to the buyer.
5. **Pays out.** The seller withdraws available money to their bank account.
6. **Reconciles.** Every day Atlas compares its ledger with the bank's statement and explains every difference.
7. **Reports.** The marketplace is told of each change by a signed webhook.

## Why it is hard

Three problems carry the project. Each gets a deep dive with measurements, and everything else is kept deliberately
thin.

1. **Hot accounts.** Every payment and every payout touches the one ledger account that mirrors the bank balance. A
   correct ledger that serialises all work on one row is slow; a fast one that loses an update is wrong. The ledger
   has to be both correct and fast under concurrent postings.
2. **Exactly once, with a bank that times out.** A payout request can time out after the bank has already sent the
   money. Bank notifications arrive twice, late or out of order. Messages between services are delivered at least
   once. Each instruction must still take effect exactly once, across a database, a message broker and an external
   system that share no transaction.
3. **Reconciliation.** The ledger is only a claim about the bank account. The statement is the evidence. Matching
   them, and handling what does not match, is how wrong money is found.

Two smaller problems run through all three: keeping one marketplace's money and data invisible to another, and never
creating or losing a cent by rounding.

## The promises

These are the money invariants. Tests at every level, the load tests and the game days check them, and an independent
checker recomputes them from the databases after every run.

| # | Promise |
|---|---|
| I1 | Every journal entry balances: its debits equal its credits. |
| I2 | The journal is append-only. A mistake is corrected by a new entry that points at the old one. |
| I3 | A seller's pending and available balances never go below zero, however many requests race. |
| I4 | The ledger's bank account equals the sum of everything Atlas owes: seller balances, marketplace fees, money in transit and suspense. |
| I5 | Every external instruction and event takes effect exactly once: an API request, a bank notification, a message. |
| I6 | Rounding never creates or destroys money. The seller's share and the fee add up to the payment, to the cent. |
| I7 | After reconciliation, every difference between the ledger and the bank statement is an open, named break. |
| I8 | No request can read or move another marketplace's money. |

## Why this problem and not another

Two other products were considered. The decision is recorded in [ADR-0002](adr/0002-build-a-marketplace-wallet.md).

- **A merchant payment gateway.** The ledger becomes a supporting part, and several payment providers would have to
  be simulated.
- **Cross-border QR payments.** Two national payment schemes and a foreign-exchange desk would have to be simulated:
  more to fake than to build.

The marketplace wallet puts the ledger at the centre and needs only one simulated bank.
