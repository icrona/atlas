# The problem

> Status: design. Nothing described here is built yet.

## In one paragraph

An online marketplace takes money from a buyer before the seller has delivered. Until the order completes, someone
has to hold that money safely, know at every moment whose it is, release it at the right time, and pay it out to the
seller's bank. Atlas does this: it is a wallet and payout platform that marketplaces integrate through an API.

Atlas is a demonstration system. It will move no real money and will talk to a simulated bank.

## Who is involved

| Actor | Role | How they reach Atlas |
|---|---|---|
| Marketplace | The customer of Atlas, and a tenant. Runs a shop front where buyers and sellers meet. | Its backend will call the Atlas API and receive webhooks. Its staff will use the console. |
| Seller | Sells on a marketplace and will have a wallet in Atlas. | Through the marketplace's own app. A seller will never log in to Atlas. |
| Buyer | Pays for an order by bank transfer. | Never. The buyer only talks to their own bank. |
| Operator | Atlas staff who watch the money and fix what the system cannot fix alone. | The operator console. |
| Bank | Holds the real money in one safeguarding account. Simulated. | A bank API in both directions, and a statement file. |

The bank:

- accepts transfers to virtual account numbers under a prefix that belongs to Atlas. Atlas gives each payment a number
  of its own, so an incoming transfer can be matched to it;
- reports incoming transfers;
- sends outgoing transfers;
- produces a daily statement.

## What Atlas will do

1. **Take a payment.** The marketplace asks for a payment for an order. Atlas answers with a virtual account number.
   The buyer transfers the money to it, and the bank tells Atlas.
2. **Hold it.** The money sits in the seller's pending balance. It belongs to the order, not yet to the seller.
3. **Release it.** When the marketplace confirms delivery, the money moves to the seller's available balance, minus
   the marketplace's fee.
4. **Refund it.** If the order is cancelled before release, the full amount goes back to the account that paid.
5. **Pay out.** The seller withdraws available money to their bank account.
6. **Reconcile.** Every day Atlas compares its ledger with the bank's statement and explains every difference.
7. **Report.** The marketplace is told of each change by a signed webhook.

## Why it is hard

Four problems carry the project. Each will get a deep dive with measurements.

1. **Hot accounts.** Every movement of money through the bank touches the one ledger account that mirrors the bank
   balance. A correct ledger that serialises all work on one row is slow. A fast one that loses an update is wrong. The
   ledger has to be both correct and fast under concurrent postings.
2. **Exactly once, with a bank that times out.** A payout request can time out after the bank has already sent the
   money. Bank notifications arrive twice, late or out of order. Messages between services are delivered at least
   once. Each instruction must still take effect exactly once, across a database, a message broker and an external
   system that share no transaction.
3. **Reconciliation.** The ledger is only a claim about the bank account. The statement is the evidence. Matching
   them, and handling what does not match, finds errors.
4. **Losing a machine.** Every service will run as several instances (running copies). A database primary (the server
   that takes the writes) will fail over to a standby (a copy). A message broker will die. Atlas has to stay correct
   through each, with no effect twice. A commit that Atlas acknowledged (one it has confirmed to the caller) survives
   the loss of any one server. The conditions: one server is lost at a time, and the commit's wait for a copy was not
   cut short.

Two smaller problems run through all four: keeping one marketplace's money and data invisible to another, and never
creating or losing a cent by rounding.

## The promises

These are the money invariants. Tests at every level, the load tests and the game days (scripted failure drills) will
check them. An independent checker will recompute I1 to I7 from stored rows. I8 will be checked by a test on every
endpoint.

| # | Promise |
|---|---|
| I1 | Every journal entry balances: its debits equal its credits. |
| I2 | The journal is append-only. A mistake is corrected by a new entry that points at the old one. |
| I3 | A seller's pending and available balances never go below zero, however many requests race. |
| I4 | The ledger's bank account equals the sum of everything Atlas owes: seller balances, marketplace fees, money in transit and suspense (money whose owner is not yet known). |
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
