# Scope

## In version 1

| # | Journey | Started by | Result |
|---|---|---|---|
| J1 | Onboard a marketplace and its sellers | Operator, then the marketplace | A tenant with API keys; a wallet per seller; a payout bank account per seller |
| J2 | Take a payment | Marketplace, then the buyer through the bank | Money held in the seller's pending balance |
| J3 | Release a payment | Marketplace | Seller's available balance grows; the marketplace earns its fee |
| J4 | Refund a payment | Marketplace | The full amount returns to the buyer |
| J5 | Pay out | Marketplace, for a seller | Money leaves the seller's available balance and arrives at their bank |
| J6 | Reconcile the day | The bank's statement file | Every statement line matched, or a break opened and resolved |
| J7 | Tell the marketplace | Atlas | A signed webhook per change, retried until delivered or dead-lettered |
| J8 | Operate | Operator | Dashboards, alerts and runbooks; stuck money found and fixed |

## Console screens

**Marketplace console**, for marketplace staff:
- Sellers, with pending and available balances.
- Payments: list, and a detail page with the payment's timeline.
- Payouts: list and status.
- Webhooks: endpoints, deliveries and replay.

**Operator console**, for Atlas staff:
- Marketplaces and their API keys.
- Ledger explorer: accounts, journal entries and the trial balance.
- Reconciliation: statements, breaks and their resolution.
- Attention queue: payouts with an unknown outcome, unmatched bank credits, returned refunds.
- Simulator panel, in development only: make a buyer transfer, inject bank faults, produce a statement.

## Business rules that shape the design

- **Currency.** Singapore dollars only. Amounts are whole cents. Every amount still carries its currency, so a second
  currency can be added later without changing the model.
- **Paying in.** The buyer must transfer the exact amount before the payment expires (24 hours by default). A wrong
  amount, a late transfer or an unknown virtual account goes to suspense for an operator to decide.
- **Fee.** The marketplace's commission: a rate in basis points plus a fixed amount, set per marketplace. It is
  rounded half up to the cent and the seller receives the remainder. It is fixed when the payment is created and
  taken at release.
- **Refund.** Full amount only, and only while the money is held. The fee is not charged.
- **Payout.** Any amount up to the available balance, to the seller's one registered bank account. No payout fee.
- **Reconciliation.** One statement per day for the safeguarding account. A ledger posting with no statement line is
  not a break until a grace period has passed.

## Out of scope, and why

| Left out | Why |
|---|---|
| Cards and card data | Keeps Atlas outside card-industry rules. Bank transfer is the only way to pay in. |
| Identity checks and screening of sellers | A status field stands in for them. They are a separate product. |
| A real bank connection, real money | This is a demonstration. |
| More than one currency, foreign exchange | Roughly doubles the ledger and reconciliation work. The model leaves room for it. |
| Partial refunds, disputes, chargebacks | Refund logic grows quickly and adds no new architectural problem. |
| Payout fees, paying out marketplace fees, interest | More entry types, no new problem. |
| Automatic release on a timer | Release is always an explicit call. |
| Returning unidentified money to its sender | It waits in suspense for an operator. A return is a refund variant and adds no new problem. |
| Seller logins, mobile apps | Sellers act through the marketplace. |
| Invoicing, tax, accounting exports | A different domain. |
| Legal compliance | Safeguarding is modelled as an invariant, not as a regulatory claim. |

## What is simulated

| Simulated | By | Notes |
|---|---|---|
| The bank | `bank-sim`, a service in this repo | Virtual accounts, credit notifications, transfers, status enquiry, daily statement. Faults can be injected: duplicates, delays, reordering, timeouts after success, rejections, statement errors. |
| Buyers | `bank-sim` | A transfer is made by an API call or from the simulator panel. |
| Marketplaces | Seed data and a load script | Two fictional marketplaces with sellers. |
| The cloud | LocalStack | Object storage, queues, key management, secrets and a key-value store, created by Terraform. |

## Targets

These are starting targets. Milestone 5 measures them on reference hardware, a GitHub-hosted runner with 4 virtual
CPUs and 16 GB of memory, and each is then met or revised with the reason written down.

| Target | Value | Measured by |
|---|---|---|
| Invariant violations under load and injected faults | 0 | The independent invariant checker after every run |
| Ledger postings sustained, with one hot account in every posting | 300 per second, 99th percentile under 150 ms | Load test |
| Create-payment API | 100 requests per second, 99th percentile under 300 ms | Load test |
| Bank notification to money held | 99th percentile under 1 second | Trace-derived metric |
| Event to first webhook attempt | 99th percentile under 5 seconds | Metric |
| Reconcile a statement of 100,000 lines | Under 2 minutes, memory flat | Benchmark |
| Committed journal entries lost in a crash | 0 | Game day |
| Restore the ledger from backup | Under 15 minutes | Restore drill |

## Cut line

If time runs short, things are dropped in this order. Journeys J1 to J7 are never cut.

1. The key-value store: idempotency records and rate limits move into PostgreSQL.
2. Kubernetes beyond one Helm deployment.
3. Operator console extras: the trial-balance page and the simulator panel.
