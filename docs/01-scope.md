# Scope

> Status: design. Nothing described here is built yet.

## In version 1

| # | Journey | Started by | Result |
|---|---|---|---|
| J1 | Onboard a marketplace and its sellers | An operator creates the marketplace and binds its first admin; the admin creates the API key and the webhook endpoint; the marketplace adds sellers | A tenant with an API key and a webhook endpoint; a wallet per seller; a payout bank account per seller |
| J2 | Take a payment | Marketplace, then the buyer through the bank | Money held in the seller's pending balance |
| J3 | Release a payment | Marketplace | Seller's available balance grows; the marketplace earns its fee |
| J4 | Refund a payment | Marketplace | The full amount returns to the account that paid |
| J5 | Pay out | Marketplace, for a seller | Money leaves the seller's available balance and arrives at their bank |
| J6 | Reconcile the day | The bank's statement file | Every statement line matched, or a break opened and resolved |
| J7 | Tell the marketplace | Atlas | A signed webhook per change, retried until delivered or dead-lettered |
| J8 | Operate | Operator | Dashboards, alerts and runbooks; stuck money found and fixed |

## Console screens

Version 1 will have these screens. Every console sign-in will need a second factor (a passkey or a one-time code).
Sensitive actions will ask the user to sign in again ([ADR-0022](adr/0022-console-sign-in-with-a-second-factor.md)).

| Role | Allows |
|---|---|
| `ops_viewer` | Operator: read everything in the operator console |
| `ops_agent` | Operator: read, and make the corrections to money |
| `ops_admin` | Operator: read, and administer marketplaces |
| `marketplace_viewer` | Marketplace staff: read their own marketplace |
| `marketplace_admin` | Marketplace staff: read; manage API keys, staff and webhook endpoints; read the access log; send the test event; rotate webhook secrets; replay deliveries |

The console has no route that moves a marketplace's money. Release, refund and payout will exist only on the signed
API, which the marketplace's backend calls. A `marketplace_admin` session can create an API key, and a key moves money.

Webhook endpoints will be changed only in the console: register, delete, rotate a secret and send a test event. An API
key can list endpoints and deliveries, and replay a delivery.

**Marketplace console**, for marketplace staff:
- Sellers, with pending and available balances.
- Payments: list, and a detail page with the payment's timeline.
- Payouts: list and status.
- Webhooks: endpoints (register, delete, rotate a secret, send a test event), deliveries and replay.
- API keys: create, list and revoke.
- Team: bind and unbind staff (give a person a role in the marketplace, or take it away). The last admin cannot be
  unbound.
- Access log: who changed keys, staff, webhook endpoints or suspension, and when.

**Operator console**, for Atlas staff:
- Marketplaces:
  - create, fee rule and onboarding checklist;
  - staff: an operator binds an admin only when the marketplace has none, and can unbind anyone, with a reason;
  - the list of API keys with revoke, and the list of webhook endpoints with delete;
  - suspend and resume. Before a resume, the screen shows the keys, endpoints and staff, with what changed in the 30
    days before the suspension.
- Ledger explorer: accounts, journal entries and the trial balance (the list of all account balances).
- Reconciliation: statements, breaks and their resolution.
- Attention queue, the list of things that need an operator: unmatched credits, unmatched debits, unknown outcomes,
  returned refunds, reversed holds (a pay-in that was undone), contradicted statuses, rejected statements and breaks.
- Audit trail: who did what, and when.
- Simulator panel, in development only: make a buyer transfer, inject bank faults, produce a statement.

## Business rules that shape the design

- **Currency.** Singapore dollars only. Amounts are whole cents. Every amount still carries its currency, so a second
  currency can be added later without changing the model.
- **Marketplaces.** An `ops_admin` creates a marketplace. It can have sellers once it is active.
- **Suspension.** An `ops_admin` can suspend a marketplace, with a written reason, and resume it.
  - Commands from its API keys and its console will be refused. Reads will still work.
  - Money already moving will not be stopped. Webhooks will still go out, and operators can still correct.
  - It will take effect within 60 seconds.
- **Paying in.** The buyer must transfer the exact amount before the payment expires (24 hours by default).
- **Expiry.** The expiry scheduler acts 15 minutes after the expiry time, so that a late notification can still arrive. An
  expired payment stays expired.
  - Remaining risk: if a notification is lost for longer than that, the buyer's money is returned even though they
    paid in time.
- **Suspense.** Money whose owner is not yet known waits in suspense: a wrong amount, a late transfer or an unknown
  virtual account. An operator has four exits, and each credit takes one:
  - assign it to a payment that is awaiting payment, if the amounts are equal;
  - assign it to a seller, with a written reason, naming a settled payout of that seller that the bank sent back. The
    credit cannot be larger than the payout, and a payout can be named once;
  - return it to its sender;
  - offset it, with a written reason, against an unmatched debit of the same amount. An unmatched debit is money that
    left the bank and settles no instruction by the normal path.
- **Fee.** The marketplace's commission: a rate in basis points plus a fixed amount, set per marketplace. It is
  rounded half up to the cent and the seller receives the remainder. It is fixed when the payment is created and
  taken at release. A payment whose amount does not cover the fee is refused at creation.
- **Largest payment.** 10,000,000.00 SGD, a [platform setting](04-system-design.md#limits). It limits the creation of a
  payment, never the recording of money that has arrived.
- **Refund.** Full amount only, and only while the money is held. It returns the bank credit to its sender. The fee is
  not charged.
- **Payout.** Any amount up to the available balance, to the seller's one registered bank account. No payout fee.
- **Reconciliation.** One statement per day for the safeguarding account (the bank account that holds customer money).
  A break is a difference between the statement and the ledger.
  - Grace period: one statement. A journal entry on the bank account with no line on the statement of its value date
    (the day the bank is taken to have moved the money) is a break only if the statement of the day after does not
    have it either.
  - An operator resolves a break with one of three resolutions. Not every resolution is allowed for every break.
    - `INGEST`: post a movement that is on the statement and missing from the ledger.
    - `REVERSE`: undo a ledger posting for a movement that the bank never made.
    - `WRITE_OFF`: post the difference to suspense.
- **Rejected statement.** A statement that fails its own checks is rejected: its opening balance plus its lines must
  equal its closing balance, and it must open where the previous one closed. A corrected file for that date can be
  loaded.
- **Final states.** A settled or returned payout or refund is final. A bank notification or a status enquiry cannot
  change it. Only a statement can correct it, at most once in each direction.
- **Unknown outcomes.** Sometimes Atlas cannot tell whether the bank acted on an instruction (a payout or a refund).
  If an instruction has not reached an end 24 hours after its money was reserved, an operator can mark it as not paid,
  with a written reason.
  - The operator must also state that the bank confirmed, outside the API, that the instruction was not paid and will
    not be. Without that statement the mark is refused.
  - Limit: if the bank did pay, and the marketplace sends a new payout or refund after the mark, the same person is
    paid twice. Atlas's own retries cannot cause that; a wrong mark can.
  - Limit: if the seller has spent any part of the returned money, the ledger refuses the late settle (the entry for a
    debit that the statement shows later) and the **whole** amount is a shortfall (Atlas owes more than the bank
    holds). For a refund, "spent" means the payment was released or refunded again.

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
| Covering a shortfall with the platform's own money | A write-off can leave Atlas owing more than the bank holds. The shortfall stays visible in the suspense figures and their alerts. |
| Passing a surplus left by a write-off to its owner | It stays named in suspense. |
| A refund the bank keeps rejecting, for example to a closed account | The payment stays held, or the credit stays in suspense. |
| Special handling of a refund the bank sends back after it settled | It arrives as an unmatched credit. It can be returned to the same account again, offset or left in suspense. |
| Replacing a statement that was accepted | Only a rejected statement can be loaded again. |
| Protection from a wrong "not paid" decision | If the bank did pay, and the marketplace sends a new payout or refund after the mark, the same person is paid twice. Atlas's own retries cannot cause that; a wrong mark can. If the seller has spent any part of the returned money, the ledger refuses the late settle and the **whole** amount is a shortfall. For a refund, "spent" means the payment was released or refunded again. |
| Reopening an expired payment | Expired is final. Money that arrives for it goes to suspense as an unmatched credit. An operator chooses its exit, usually a return to its sender. |
| Seller logins, mobile apps | Sellers act through the marketplace. |
| Closing a marketplace | Its balances would have to be paid out first. It can be suspended. |
| A second operator approving a correction or an access change | One operator with the right role acts alone. This stays a risk. An `ops_admin` can take over a marketplace: unbind its admins, bind an account they control, and create a key. It takes two audited commands and raises an alert. A real deployment would require a second operator. |
| One person serving several marketplaces | One person serves one marketplace. |
| Invitations for marketplace staff | A binding typed for the wrong person gives that person access. |
| A waiting time after a payout destination changes | A payout can use the new account at once. So a leaked API key can change the account and pay out to it. |
| Recognising a repeated command after 90 days | The command log, which stores results for repeats, keeps a row for 90 days. A repeat after that is a new command. |
| Creating people in the identity provider from Atlas | It is the identity provider's job. A person exists there before Atlas can bind them to a marketplace. |
| Invoicing, tax, accounting exports | A different domain. |
| Legal compliance | Safeguarding is modelled as an invariant, not as a regulatory claim. |
| More than one cluster or region | Recovery from the loss of the whole cluster is a restore from backup. |
| Splitting the ledger across several primaries (database servers that take writes) | The path is described, not built. |
| A service mesh | The calls between services are few. Their rules live in the services. |

## What is simulated

| Simulated | By | Notes |
|---|---|---|
| The bank | `bank-sim`, a service to be written in this repo | It will accept transfers to virtual accounts and provide credit notifications, transfers, status enquiry and a daily statement. It will inject faults: duplicates, delays, reordering, timeouts after success, rejections, statement errors. |
| Buyers | `bank-sim` | A transfer will be made by an API call or from the simulator panel. |
| Marketplaces | Seed data and a load script | Two fictional marketplaces with sellers. |
| The company's sign-in system | Keycloak (an open-source identity provider), running locally | The seed step will create the demo users. No credential is committed. |
| The cloud | LocalStack (a local emulator of AWS) | Object storage, queues, key management, secrets and a key-value store, to be created by Terraform. |

The reference topology (Atlas on Kubernetes, with replicated databases and brokers) will run on one machine. Its nodes
are containers. It can show the loss of an instance (a running copy of a service), a node or a database primary. It cannot show the loss of a
machine, a zone or a region.

## Included to show a practice

Atlas is also a showcase, so a few parts are here because the practice is worth showing, not because this problem
needs them. Each is kept small.

| Part | What the problem needs | Why it is here |
|---|---|---|
| A key-value store (DynamoDB) for idempotency records and rate limits | PostgreSQL would do | To show a second kind of store with expiry. First on the cut line. |
| Reading lists from standbys (database copies) | This load does not need it | The standbys exist for redundancy, so using them costs little. |
| Autoscaling `edge-api` | The load is synthetic | To show the mechanism. |
| Burn-rate alerts | Nothing is hosted | To show how the objectives would be watched. Windows are scaled to a test run. |

## Targets

These are starting targets. Nothing has been measured. Milestone 5 will measure them on reference hardware, a
GitHub-hosted runner with 4 virtual CPUs and 16 GB of memory. Each is then met or revised with the reason written down.
Milestone 2 measures posting throughput first.

| Target | Value | To be measured by |
|---|---|---|
| Invariant violations under load and injected faults | 0 | The independent invariant checker after every run |
| Journal entries posted per second, sustained, with the one hot account in every entry, on one PostgreSQL server | 300 per second, 99th percentile under 150 ms | Load test |
| The same in the reference topology, where every commit waits for a standby (a database copy) | No target: measured and reported | Load test on `kind` |
| Create-payment API | 100 requests per second, 99th percentile under 300 ms | Load test |
| Bank notification to money held | 99th percentile under 1 second | Metric |
| Event to first webhook attempt | 99th percentile under 5 seconds | Metric |
| Reconcile a statement of 100,000 lines | Under 2 minutes, memory flat | Benchmark |
| Durability: a commit that Atlas acknowledged survives the loss of any one server. Conditions: one server lost at a time; the commit's wait was not cut short | Every acknowledged command still there | Failover drill on `kind`, then a check that every command the load generator saw acknowledged still exists and has its entries |
| Restore the ledger database from backup | Under 15 minutes. The whole [restore procedure](05-operations-view.md#what-a-restore-loses-and-the-order-of-work) takes longer. | Restore drill |
| The pod of a PostgreSQL primary is killed | Writes resume within 60 seconds | Failover drill on `kind` |
| The node of a PostgreSQL primary is lost | No target: measured and reported | Failover drill on `kind` |
| Loss of one instance of any service, or of one Kafka broker | No journey fails. No effect happens twice. | Game day on `kind` |
| Rolling update of every service under load | No failed request, counted at the edge by a client that does not retry | Rollout drill on `kind` |

Throughput and latency targets are still judged on Docker Compose with one instance. On `kind` (Kubernetes running in
containers on one machine) the same load test records what replication costs.

## Cut line

If time runs short, things are dropped in this order. Journeys J1 to J7 are never cut.

1. The key-value store: idempotency records and rate limits move into PostgreSQL.
2. Kubernetes extras: autoscaling, reading lists from standbys and the node-drain drill.
3. Operator console extras: the trial-balance page and the simulator panel.

Replication, two instances of every service and the primary-failover drill are not cut.
