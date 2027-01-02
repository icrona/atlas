# Architecture

> Status: design. As of milestone 2, these pieces are built: `ledger` with its database roles and tenant isolation,
> `edge-api` with one development route, a one-page console, the Compose stack and the telemetry containers. The other
> services, Kafka, Keycloak, the reverse proxy and several instances of a service are not built yet.

What are the pieces of Atlas, why does each exist, who calls whom and how, and what does a core service look like
inside? The words used here are defined in [the domain model](02-domain-model.md).

The views go from the outside in: context, containers, then components. A *container* here means a separately running
program or data store, not only a Docker container. [Section 7](#7-running-as-a-distributed-system) says how the
containers run as several instances.

## 1. System context

```mermaid
flowchart LR
    STAFF["Marketplace staff"]
    OPER["Operator<br/>Atlas staff"]
    MKT["Marketplace backend<br/>external"]
    ATLAS["Atlas<br/>wallet and payout platform"]
    BANK["Bank<br/>external, simulated"]
    BUYER["Buyer"]

    STAFF -->|"console"| ATLAS
    OPER -->|"console"| ATLAS
    MKT -->|"API calls"| ATLAS
    ATLAS -->|"webhooks"| MKT
    BUYER -->|"bank transfer"| BANK
    BANK -->|"credit notifications, statement file"| ATLAS
    ATLAS -->|"transfers and enquiries"| BANK
```

- A marketplace is a tenant. Its backend integrates with Atlas. Its staff use the console.
- A buyer never touches Atlas. They only transfer money at their own bank.
- A seller never logs in. Sellers act through the marketplace.
- The bank is simulated by `bank-sim`. It lives in this repository but is not part of Atlas.

## 2. Containers

### 2.1 What runs, and why

| Container | Technology | Context | Owns | Why it exists |
|---|---|---|---|---|
| Console | React and TypeScript single-page app, built with Vite | none | Nothing. Talks only to `edge-api`. | Screens for marketplace staff and operators |
| `edge-api` | Go | Tenancy and Access | PostgreSQL database `edge`: marketplaces and their state, sellers, API keys, console roles, the command log, the inbox, attention items and the audit log. Key-value store (DynamoDB): idempotency records and rate-limit counters. | The one public entry point: authentication, tenancy, the public API |
| `payments` | Java 25, Spring Boot | Payments | PostgreSQL database `payments` | The life of payments, refunds and payouts. Talks to the bank. |
| `ledger` | Java 25, Spring Boot | Ledger | PostgreSQL database `ledger` | Records every movement of money and guards the balances |
| `recon` | Go | Reconciliation | PostgreSQL database `recon`. Reads statement files from object storage (S3) through a queue (SQS). | Compares the ledger with the bank's statement |
| `webhook-dispatcher` | Go | Notifications | PostgreSQL database `webhooks`. Reads signing secrets from Secrets Manager. | Delivers webhooks to servers Atlas does not control |
| PostgreSQL | PostgreSQL. One server locally; two replicated clusters in the [reference topology](#71-the-reference-topology) | none | The five service databases: `edge`, `payments`, `ledger`, `recon`, `webhooks`. Also the identity provider's database, `keycloak` | Holds each service's state, and the identity provider's |
| Kafka | Apache Kafka, KRaft mode (no ZooKeeper). One broker locally; three in the reference topology | none | Topics | Carries events between services |
| Identity provider | Keycloak, an open-source OpenID Connect (login protocol) provider | none | Console users, passwords, second factors and sign-in sessions, in its own database `keycloak`. Atlas stores no password or factor. | Signs console users in, with a second factor |
| Telemetry | OpenTelemetry Collector, Prometheus, Loki, Tempo, Grafana | none | Traces, metrics, logs | Shows what the system is doing |
| Cloud services | LocalStack (a local emulator of AWS): S3, SQS, KMS, Secrets Manager, DynamoDB, created by Terraform | none | Its own objects, queues, keys and records | Files, queues, encryption keys, secrets, key-value data |
| `bank-sim` | Go, in `sim/bank-sim`, outside `services/` | Bank (external) | Its own state, in an embedded file database on its own volume | Stands in for the bank and the buyers |

No service reads another service's database, and none reads `keycloak`.

`bank-sim` is never restored together with Atlas. A restart keeps its state. Deleting its volume is a full reset of the
environment.

### 2.2 Request path

These are the synchronous calls. The caller waits for an answer.

```mermaid
flowchart TB
    CON["Console"]
    IDP["Identity provider<br/>Keycloak"]
    MKT["Marketplace backend<br/>external"]
    BANK["bank-sim<br/>external bank"]

    EDGE["edge-api<br/>Go"]
    PAY["payments<br/>Java"]
    LED["ledger<br/>Java"]
    REC["recon<br/>Go"]
    HOOK["webhook-dispatcher<br/>Go"]

    CON -->|"sign in: OpenID Connect"| IDP
    CON -->|"REST"| EDGE
    MKT -->|"REST, signed"| EDGE
    BANK -->|"REST, signed"| EDGE
    EDGE -->|"gRPC: commands, queries"| PAY
    EDGE -->|"gRPC: queries only"| LED
    EDGE -->|"gRPC"| REC
    EDGE -->|"REST: simulator, development only"| BANK
    EDGE -->|"gRPC"| HOOK
    PAY -->|"gRPC: OpenAccount, PostEntry"| LED
    PAY -->|"REST: transfer, enquiry"| BANK
    REC -->|"gRPC: ListEntries, GetBalance, reads only"| LED
    REC -->|"gRPC: replay, reverse and write off bank facts, read totals"| PAY
    HOOK -->|"HTTPS POST, signed"| MKT
```

### 2.3 Events and cloud edges

These are the asynchronous paths (events and files) and the use of cloud services.

```mermaid
flowchart LR
    LED["ledger"]
    PAY["payments"]
    REC["recon"]
    HOOK["webhook-dispatcher"]
    EDGE["edge-api"]
    BANK["bank-sim"]
    KAFKA[["Kafka"]]

    subgraph CLOUD["Cloud services on LocalStack"]
        S3[("S3")]
        SQS[["SQS"]]
        KMS["KMS"]
        SM["Secrets Manager"]
        DDB[("DynamoDB")]
    end

    LED -.->|"ledger.entries.v1"| KAFKA
    PAY -.->|"payments.events.v1"| KAFKA
    REC -.->|"recon.events.v1"| KAFKA
    KAFKA -.->|"ledger entries"| REC
    KAFKA -.->|"payment events"| HOOK
    KAFKA -.->|"payment and recon events"| EDGE

    BANK -.->|"statement file"| S3
    S3 -.->|"object notification"| SQS
    SQS -.->|"new file"| REC
    REC -->|"read file"| S3

    PAY -->|"encrypt account number"| KMS
    EDGE -->|"encrypt API secret"| KMS
    HOOK -->|"create and read signing secrets"| SM
    REC -->|"encrypt counterparty account"| KMS
    PAY -->|"bank API credentials, token signing key"| SM
    EDGE -->|"bank signing secret, token signing key"| SM
    REC -->|"statement secret, token signing key"| SM
    EDGE -->|"idempotency, rate limits"| DDB
```

- `webhook-dispatcher` creates an endpoint's signing secret in Secrets Manager when the endpoint is registered, returns
  it once, and reads it when sending.
- `payments` reads its credentials for the bank API from Secrets Manager. `edge-api` reads the secret that verifies
  the bank's signed calls. `recon` reads the bank's statement secret, which checks the signature at the end of a
  statement file.
- `edge-api`, `payments` and `recon` each read their own private key for signing internal tokens. By policy, no other
  service can read it. The limit of that claim is under [database roles](#46-database-roles).
- `recon` calls KMS because it stores the counterparty account of each statement line encrypted.
- Database backups will also go to S3. See [the operations view](05-operations-view.md#10-backups-and-restore).
- Every service sends its traces, metrics and logs to the OpenTelemetry Collector over OTLP, the OpenTelemetry
  protocol. The pipeline is in [the operations view](05-operations-view.md).

### 2.4 Who may call what

| Caller | Proves itself with | May call |
|---|---|---|
| A marketplace's backend | API key signature | `/v1`, except API keys, staff, the access log and changes to webhook endpoints |
| Marketplace staff, in the console | Token with a second factor, from the marketplace console's client | `/v1` reads. With `marketplace_admin`: API keys, staff, the access log, webhook endpoints, the test event, secret rotation and replay |
| An operator, in the console | Token with a second factor and an operator role, from the operator console's client | `/ops/v1`, and `/dev/v1` where it exists, on the operator host |
| The bank | The bank's signature | `/bank/v1` |

- The roles are `ops_viewer`, `ops_agent`, `ops_admin`, `marketplace_viewer` and `marketplace_admin`.
- API key routes accept only a console token, so a leaked API key cannot create another key.
- **Webhook endpoints are changed in the console only.** Registering, deleting, rotating a secret and sending a test
  event need `marketplace_admin`, with step-up (none for the test event). An API key may list endpoints, list
  deliveries and replay a delivery, and nothing else about webhooks. So a leaked API key cannot silence or redirect a
  webhook.
- **A marketplace manages its own staff.** A `marketplace_admin` binds and unbinds users at `/v1/staff`, with step-up,
  and cannot unbind the marketplace's last `marketplace_admin`. An `ops_admin` may bind only when the marketplace has
  no `marketplace_admin`: the first one, or recovery. An `ops_admin` may unbind anyone, with a reason. A marketplace
  admin's unbind needs no reason.
- Unbinding takes effect at once, because `edge-api` reads the binding on every request. Removing an operator role at
  the identity provider takes effect within the 5-minute life of a token.
- **Two console clients, two audiences.** The identity provider has one client for the marketplace console and one for
  the operator console. `edge-api` requires the operator audience on `/ops/v1` and `/dev/v1`, and the marketplace
  audience on console calls to `/v1`.
- **The operator host.** The operator console and `/ops/v1` have their own host name. The marketplace host does not
  route `/ops/v1`. Where the network is not restricted (`kind`), this is a routing rule, not a control.
- **Development routes.** `/dev/v1` is served on the operator host, in the `local` and `ci` profiles only. It needs
  `ops_admin`, and no step-up, reason or idempotency key. In `kind` it does not exist: drill and load jobs call
  `bank-sim` inside the cluster.
- **Second factor.** `edge-api` refuses a console request whose token does not show a second-factor sign-in, with
  `SECOND_FACTOR_REQUIRED`.
- **Step-up.** A sensitive action needs a sign-in within the last 5 minutes, or `edge-api` answers `STEP_UP_REQUIRED`.
  After signing in again, the user confirms the pending command before the console sends it.
- **The console has no route that moves a marketplace's money.** Release, refund and payout exist only on the signed
  API. A `marketplace_admin` session can create an API key, and a key moves money.

The reasons, the roles, the list of sensitive actions and the step-up round trip are in
[ADR-0022](adr/0022-console-sign-in-with-a-second-factor.md).

## 3. Who calls whom

### 3.1 The three styles

| Style | Used when | Carried by |
|---|---|---|
| Synchronous call | The caller needs a yes or no now | REST outside Atlas, gRPC inside |
| Event | A fact has happened and others may react | Kafka. Published from a transactional outbox: the event is saved in the same database transaction as the change, then sent. |
| File | The bank reports a whole day | S3, announced through SQS |

### 3.2 Synchronous calls

| From | To | How | What for |
|---|---|---|---|
| Marketplace backend | `edge-api` | REST over HTTPS, signed requests | The public API |
| Console | `edge-api` | REST with an OpenID Connect bearer token | The console screens |
| Bank | `edge-api` | Signed REST: `POST /bank/v1/credit-notifications`, `POST /bank/v1/transfer-status` | `edge-api` verifies the signature and forwards to `payments` over gRPC |
| `edge-api` | `payments` | gRPC | Commands and queries, including `OffsetBankCredit` and `MarkInstructionNotPaid` |
| `edge-api` | `ledger` | gRPC | Queries only: accounts (`ListAccounts`, in the contract from milestone 3a), balances, entries, trial balance |
| `edge-api` | `recon` | gRPC | Statements, breaks and their resolution |
| `edge-api` | `webhook-dispatcher` | gRPC | Endpoints (with rotate, delete and test event), deliveries, replay |
| `edge-api` | `bank-sim` | REST | Forwards `/dev/v1/simulator/...`. `local` and `ci` profiles only, `ops_admin` |
| `payments` | `ledger` | gRPC `PostEntry` and `OpenAccount`, with an idempotency key | Move money, open accounts |
| `payments` | Bank | REST with an idempotency key | Send a transfer, enquire about a transfer |
| `payments` | KMS | Cloud API | Envelope encryption of account numbers: the sender's on a bank credit, and the payout destination's |
| `recon` | `ledger` | gRPC `ListEntries` and `GetBalance` (reads) | Reading bank postings to rebuild its table further back than the topic keeps, and the `SUSPENSE` balance for the shortfall figures |
| `recon` | `payments` | gRPC `IngestBankCredit`, `IngestTransferStatus`, `ReverseBankMovement`, `WriteOffBankMovement`, and the read `GetSuspenseTotals` | Send a statement line that has no posting, undo a posting the bank never made, or write off a difference an operator has decided on. Read the totals of open unmatched credits and debits for the shortfall figures |
| `webhook-dispatcher` | Marketplace backend | Signed HTTPS POST | Webhooks |

*Envelope encryption*: the data is encrypted with a data key, and the data key is encrypted by a key that stays in KMS.

`edge-api` never changes the ledger. Only `payments` posts entries. `recon` posts nothing: it asks `payments`.

An operator's command carries the operator's `Idempotency-Key` from `edge-api` through to `payments` or `recon`, so a
repeat has no second effect. The services that take commands record them
([ADR-0008](adr/0008-consistency-without-distributed-transactions.md)).

`recon` saves the claim on a break before it calls `payments`. Its break recovery scheduler tries again, with
the same keys, a break that stays `RESOLVING` for more than 60 seconds.

Seller onboarding and creating a payment are described in [the public API](04-system-design.md#1-public-api).

**Internal tokens.** Every internal call carries a short-lived signed token: a JWT (JSON Web Token) signed with EdDSA
(an elliptic-curve signature).

- Lifetime: 60 seconds.
- Claims: issuer, audience (the one service being called), subject (the actor), role, and either a marketplace id or
  the scope `platform`.
- For a console caller, the role is one of the five in [who may call what](#24-who-may-call-what). For a call that
  came with an API key, the role is `marketplace_api`.
- A call that a service starts itself carries the role `service`. `recon` carries `service` only. `payments` carries
  `service`, or the role passed on from the user's call, one of those above. Any other role is refused.
- Calls from `edge-api` to `payments` for marketplace administration need `ops_admin`. Corrections need `ops_agent`.
- `edge-api` carries `service` to `payments` in two cases only: `IngestBankCredit` and `IngestTransferStatus` for a call
  from the bank, and `RegisterMarketplace` from its job that finishes a `PENDING` marketplace.
- `edge-api`, `payments` and `recon` each have their own key pair. The private key is in Secrets Manager, readable by
  policy only by that service (see the limit under [database roles](#46-database-roles)). Public keys are configuration
  given to every receiver.
- `webhook-dispatcher` and `ledger` call no other service, so they hold no signing key. A compromised dispatcher cannot
  forge a token.
- Every receiver checks signature, issuer, audience and expiry, then this allow-list:

| Receiver | Caller | Methods | Scope |
|---|---|---|---|
| `ledger` | `payments` | `PostEntry`, `OpenAccount` | A marketplace, or `platform` |
| `ledger` | `recon` | `ListEntries` on `BANK_SAFEGUARDING` and `GetBalance` on `SUSPENSE` only | `platform` |
| `ledger` | `edge-api` | Queries, including `ListAccounts` | A marketplace, or `platform` for operators |
| `payments` | `edge-api` | Commands and queries, including `OffsetBankCredit` and `MarkInstructionNotPaid` | A marketplace, or `platform` for operator actions and bank calls |
| `payments` | `recon` | `IngestBankCredit`, `IngestTransferStatus`, `ReverseBankMovement`, `WriteOffBankMovement`, the read of open unmatched totals | `platform` |
| `recon` | `edge-api` | Queries and resolve | `platform`, an operator role. Resolve needs `ops_agent` |
| `webhook-dispatcher` | `edge-api` | Endpoints, deliveries, test, rotate, delete and replay | A marketplace: the caller's own, or the one an operator's route names |

`ledger.PostEntry` refuses an entry whose accounts are not all owned by the token's marketplace or by the platform. An
entry that names no marketplace needs a `platform` token. A `platform` token can post only when it comes from
`payments`. The reasons are in [ADR-0014](adr/0014-identity-tenancy-and-isolation.md).

### 3.3 Events

| Topic | Carries | Published by | Consumed by |
|---|---|---|---|
| `ledger.entries.v1` | `EntryPosted` | `ledger` | `recon` |
| `payments.events.v1` | Payment, refund, payout, bank credit and bank debit events | `payments` | `webhook-dispatcher`, `edge-api` |
| `recon.events.v1` | Statement and break events | `recon` | `edge-api` |

`edge-api` consumes events only to fill the operator attention queue. Topics, keys and failure handling are in
[the system design](04-system-design.md).

### 3.4 Files

`bank-sim` writes the daily statement file to S3. S3 notifies an SQS queue. `recon` reads the queue, then the file.

## 4. Inside a service

### 4.1 Ports and adapters

The services use *hexagonal architecture*, also called ports and adapters. A *port* is an interface the core offers
or needs. An *adapter* connects a port to a technology such as gRPC or PostgreSQL.

The dependency rule is: **adapters → application → domain**. The domain depends on nothing. The decision is in
[ADR-0010](adr/0010-hexagonal-architecture-enforced-in-ci.md).

In the two diagrams below, arrows show calls. Outbound adapters implement interfaces that the application declares, so
in the source code they still depend inwards.

### 4.2 `ledger`

```mermaid
flowchart LR
    GRPC["Inbound gRPC<br/>PostEntry, OpenAccount,<br/>GetBalance, ListAccounts,<br/>ListEntries, TrialBalance"]
    RELAY["Schedulers<br/>outbox relay, trial balance"]

    subgraph CORE["Core: no technology"]
        UC["Application<br/>use cases and outbound ports"]
        DOM["Domain<br/>Account, JournalEntry,<br/>Posting, Money"]
    end

    PGA["PostgreSQL adapter<br/>accounts, journal, outbox"]
    KA["Kafka adapter<br/>publishes EntryPosted"]
    PG[("Database ledger")]
    KAFKA[["Kafka"]]

    GRPC --> UC
    RELAY --> UC
    UC --> DOM
    UC --> PGA
    UC --> KA
    PGA --> PG
    KA --> KAFKA
```

### 4.3 `payments`

```mermaid
flowchart LR
    GRPC["Inbound gRPC<br/>RegisterMarketplace, SetFeeRule,<br/>RegisterSeller, SetPayoutDestination,<br/>CreatePayment, ReleasePayment,<br/>RefundPayment, CreatePayout,<br/>IngestBankCredit, IngestTransferStatus,<br/>AssignBankCredit, ReturnBankCredit,<br/>OffsetBankCredit, ReverseBankMovement,<br/>WriteOffBankMovement,<br/>MarkInstructionNotPaid, queries"]
    SCH["Schedulers<br/>payment expiry, claim recovery,<br/>bank instruction sender,<br/>unknown-outcome enquiry, outbox relay"]

    subgraph CORE["Core: no technology"]
        UC["Application<br/>use cases and outbound ports"]
        DOM["Domain<br/>Payment, Payout, Refund,<br/>BankCredit, BankDebit, FeeRule, SellerWallet,<br/>PayoutDestination, Money"]
    end

    PGA["PostgreSQL adapter"]
    LEDA["Ledger client"]
    BANKA["Bank client<br/>anti-corruption layer"]
    KMSA["KMS adapter"]
    SECA["Secrets adapter"]
    KA["Kafka adapter"]

    PG[("Database payments")]
    LED["ledger service"]
    BANK["Bank"]
    KMS["KMS"]
    SM["Secrets Manager"]
    KAFKA[["Kafka"]]

    GRPC --> UC
    SCH --> UC
    UC --> DOM
    UC --> PGA
    UC --> LEDA
    UC --> BANKA
    UC --> KMSA
    UC --> SECA
    UC --> KA
    PGA --> PG
    LEDA --> LED
    BANKA --> BANK
    KMSA --> KMS
    SECA --> SM
    KA --> KAFKA
```

The *anti-corruption layer* translates the bank's words into the domain's words, so they never reach the domain.

### 4.4 Code layout

Java services (`ledger`, `payments`):

| Package | Holds |
|---|---|
| `domain` | Aggregates, value objects, domain events, domain services. No Spring, jOOQ, Kafka or gRPC imports. |
| `application` | Use cases (the inbound ports), outbound port interfaces, the transaction boundary |
| `adapter.in.grpc`, `adapter.in.kafka`, `adapter.in.scheduler` | What calls into the service |
| `adapter.out.postgres`, `adapter.out.kafka`, `adapter.out.ledger`, `adapter.out.bank`, `adapter.out.kms`, `adapter.out.secrets` | What the service calls out to |
| `config` | Wiring only |

ArchUnit tests (architecture rules written as tests) enforce this and fail the build.

Go services (`edge-api`, `recon`, `webhook-dispatcher`):

| Path | Holds |
|---|---|
| `internal/domain` | Domain code. Standard library imports only. |
| `internal/app` | Use cases and port interfaces |
| `internal/adapter/...` | `http`, `grpc`, `kafka`, `postgres`, `s3`, `sqs`, `kms`, `secrets`, `dynamodb` |
| `cmd/<service>/main.go` | Wiring |

An import-boundary rule in the Go linter enforces this and fails the build.

Technical code that several services need is in `libs/java` and `libs/go`, never domain code. A library may not import a
service ([ADR-0023](adr/0023-shared-technical-libraries.md)).

### 4.5 Proportion

| Program | How much structure | Why |
|---|---|---|
| `ledger`, `payments` | Full tactical domain-driven design: aggregates, repositories as ports, domain events | The rules about money live here |
| `edge-api`, `recon`, `webhook-dispatcher` | Ports and adapters with plain structs, no ceremony | The hard part is moving data between systems |
| `bank-sim` | A simple layered program, no hexagon | It is a test double, not part of Atlas |

### 4.6 Database roles

`ledger` and `payments` use row-level security: PostgreSQL itself hides the rows of other marketplaces. Each of the two
has four roles.

| Role | Used for | What it can see |
|---|---|---|
| Migrator | The migration job only. It owns the schema. | Not used by a running service |
| Tenant | Work done for one marketplace. Each transaction first sets the marketplace id, as a setting local to that transaction. | Rows of that marketplace. With no setting, no row: it fails closed. |
| Platform | Named paths with no single marketplace. `ledger`: posting an entry, the trial balance, operator queries. `payments`: bank ingestion before a credit is matched, the schedulers, operator actions. | Rows of every marketplace |
| Checker | The invariant checker only. Read-only. It is present in every database, not only these two. | Rows of every marketplace |

- The application reaches the database through two ports. A *tenant unit of work* (one transaction and what it may see)
  needs a marketplace id. A *platform unit of work* does not.
- ArchUnit rules allow the platform unit of work only in a named list of use cases.
- The tables use `FORCE ROW LEVEL SECURITY`, and the tenant role does not own them. Without both, a table owner would
  skip the policies.
- `edge`, `recon` and `webhooks` have no row-level security. `recon` holds no marketplace data. `edge` and `webhooks`
  will filter by marketplace in every query, with a cross-tenant test per endpoint.

**Who may read which secret.**

| Secret or key | May use it |
|---|---|
| KMS key for API signing secrets | `edge-api` only (decrypt) |
| KMS key for account numbers | `payments` only |
| KMS key for the counterparty account of a statement line | `recon` only |
| Webhook endpoint secrets (Secrets Manager) | `webhook-dispatcher` only |
| The bank's secrets | `edge-api` (to check the bank's calls), `payments` (to sign its own), `recon` (the statement secret) |
| Each service's token signing key (`edge-api`, `payments`, `recon`) | That service only. The others hold its public key |

- The policies will be written in Terraform and checked by the policy scan.
- **The honest limit: LocalStack's free plan does not enforce them.** So in every environment of this project a
  compromised service could read another's secret. The isolation is designed and reviewed, not demonstrated.

## 5. From contexts to containers

Each bounded context in [the domain model](02-domain-model.md) is one service. The reasons are in
[ADR-0003](adr/0003-one-service-per-bounded-context.md).

| Context | Kind | Container | Database | Contract it offers |
|---|---|---|---|---|
| Ledger | Core | `ledger` | `ledger` | `ledger.v1.LedgerService`, `ledger.entries.v1` |
| Payments | Core | `payments` | `payments` | `payments.v1.PaymentsService`, `payments.events.v1` |
| Reconciliation | Supporting | `recon` | `recon` | `recon.v1.ReconService`, `recon.events.v1` |
| Notifications | Generic | `webhook-dispatcher` | `webhooks` | `webhooks.v1.WebhookService`, signed webhooks |
| Tenancy and Access | Supporting | `edge-api` | `edge` | Public REST API under `/v1`, operator API under `/ops/v1`, bank-facing API under `/bank/v1` |
| Bank | External | `bank-sim` | Its own embedded file database | Bank API and statement file |

The console, Kafka, the identity provider, telemetry and the cloud services belong to no context.

## 6. Repository layout

One repository holds everything ([ADR-0005](adr/0005-one-public-monorepo.md)). There is no application code yet; this
is the planned layout.

| Path | What it holds |
|---|---|
| `services/` | `ledger`, `payments` (Java); `edge-api`, `recon`, `webhook-dispatcher` (Go) |
| `sim/bank-sim` | The simulated bank. Simulated external systems live outside `services/`. |
| `web/` | The React console |
| `contracts/` | protobuf, OpenAPI and event schemas |
| `e2e/` | End-to-end tests |
| `infra/` | Docker Compose, Terraform (`infra/terraform`), Helm (`infra/helm/atlas`), observability (`infra/observability`) |
| `ops/` | Runbooks, game-day scripts, load tests, and the independent invariant checker (`ops/invariant-checker`) |
| `docs/` | Problem, scope, domain model, architecture, [ADRs](adr/README.md), deep dives and postmortems |

## 7. Running as a distributed system

Atlas is designed to run as several instances of every service. An *instance* is one running copy of a service. A
PostgreSQL *cluster* is one *primary*, the server that takes writes, and its *standbys*, servers that keep a copy.

| Environment | Runs on | Shape |
|---|---|---|
| `local` | Docker Compose | One instance of each service, one PostgreSQL server, one Kafka broker |
| `ci` | Docker Compose on a runner | As `local`, with two instances of every Atlas service from milestone 3 |
| `kind` | Kubernetes in kind, four nodes on one machine | The reference topology below |

### 7.1 The reference topology

The *reference topology* is the shape in which redundancy is to be shown. Kubernetes manages the service containers:
placement, restarts, health checks, rollouts, discovery and configuration. The decisions are in
[ADR-0020](adr/0020-kubernetes-as-the-reference-runtime.md), and the layout is in
[the operations view](05-operations-view.md#8-reference-topology-on-kubernetes).

```mermaid
flowchart TB
    subgraph KIND["kind cluster: four nodes on one machine"]
        subgraph CP["Control-plane node"]
            API["Kubernetes control plane"]
        end
        subgraph W1["Worker node 1"]
            S1["edge-api, payments,<br/>recon, webhook-dispatcher"]
            L1[("pg-ledger primary")]
            M1[("pg-main standby")]
            K1[["Kafka broker 1"]]
        end
        subgraph W2["Worker node 2"]
            S2["edge-api, ledger, recon"]
            L2[("pg-ledger standby")]
            M2[("pg-main primary")]
            K2[["Kafka broker 2"]]
        end
        subgraph W3["Worker node 3"]
            S3["payments, ledger,<br/>webhook-dispatcher"]
            L3[("pg-ledger standby")]
            M3[("pg-main standby")]
            K3[["Kafka broker 3"]]
        end
        subgraph ONE["One instance each, on a worker the drills never drain"]
            LS["LocalStack"]
            IDP["Keycloak"]
            BANK["bank-sim"]
        end
        subgraph ALSO["Also one instance each"]
            ING["Ingress controller"]
            MET["Metrics server"]
        end
    end

    L1 -.->|"replicates"| L2
    L1 -.->|"replicates"| L3
    M2 -.->|"replicates"| M1
    M2 -.->|"replicates"| M3
```

- The placement is an example. The rule is that the instances of one service, the servers of one PostgreSQL cluster and
  the brokers are on different nodes.
- The spread rule holds for two instances. With four `edge-api` instances on three workers, one node holds two.
- `pg-ledger` holds the database `ledger`. `pg-main` holds `payments`, `edge`, `recon`, `webhooks` and `keycloak`. A
  commit waits until one standby has it on disk ([what a commit guarantees](#74-what-a-commit-guarantees)).
- LocalStack, Keycloak and `bank-sim` run once, on the node the drills never drain. The Ingress controller and the
  metrics server also run once.
- All five are outside Atlas's own code. Losing one of them is not covered by the redundancy.
- The console, the telemetry programs and the operators (the programs that run PostgreSQL and Kafka on Kubernetes) are
  left out of the picture.
- **What kind cannot show.** Its nodes are containers on one machine. It shows the mechanics and the behaviour when an
  instance, a node or a primary is lost. It cannot show the loss of a machine, a zone or a region. Performance figures
  taken on it are pessimistic for CPU and optimistic for the network.

### 7.2 Rules for more than one instance

The reasons are in [ADR-0021](adr/0021-several-instances-of-every-service.md). The queries and locks are in
[the system design](04-system-design.md#work-shared-between-instances).

| Concern | Rule |
|---|---|
| Requests | Any instance can serve any request. No session state, no sticky routing. |
| Shared state | It lives in the service's database, in Kafka or in the key-value store. An in-process cache may hold only data that is allowed to be stale for a stated time: API keys and their marketplace's state for 60 seconds, callers' public keys. |
| Edge idempotency and rate limits | Conditional writes and counters in the key-value store, so they hold across instances. |
| Jobs that must run once at a time | The outbox relay, the trial-balance check, the missing-statement check, retention (deleting old rows), creating journal partitions ahead of time, any balance snapshot, and `edge-api`'s job that finishes a `PENDING` marketplace. Each runs on one instance at a time: the leader, which holds a PostgreSQL advisory lock (a named lock that the application chooses) on its own session. If the leader dies or vanishes, the server ends its session and frees the lock, within the bounds of the [timeouts below](#75-timeouts-that-bound-a-silent-failure). Another instance takes it at its next try (every 5 seconds). The work is idempotent (safe to repeat), so a short overlap would do no harm. |
| Work that instances share | Sending bank instructions, enquiries, moving `SUBMITTED` to `UNKNOWN`, announcing an instruction that is not final after 24 hours, claim recovery, payment expiry, webhook deliveries, statement matching and break recovery take due rows with `SELECT ... FOR UPDATE SKIP LOCKED` (lock the row, and pass over rows already locked). A worker takes one row at a time and leases it: it writes a time until which the row is its own, and commits. Two instances never work on the same row at the same time. |
| Leases | Bank send 30 s, enquiry 30 s, webhook attempt 30 s, statement match 10 minutes (renewed while it runs), claim recovery and break recovery 60 s. Each is longer than the timeout of the work it covers. A result is saved only if the lease is still the worker's own, so a late result never overwrites a newer one. |
| Outbox order | Every `outbox` table has `seq`, from a database sequence, taken after the aggregate's row is locked. So `seq` follows commit order for one aggregate. The relay selects unpublished rows in `seq` order. It never reads "rows above a number it remembers", so a row that commits late is not skipped. |
| Kafka consumers | One consumer group per service. Its partitions are shared among the instances. A rebalance (partitions moving between instances) can deliver a message twice: the inbox, the record of messages already handled, drops the repeat. Order holds per key, because a key always maps to one partition. |
| Old events | Every event carries `aggregate_version`, a counter on the aggregate's row that grows with each state change. A consumer that keeps state per aggregate (the attention queue) ignores an event older than the one it has applied. `recon` adds up postings, a sum that does not depend on their order. |
| Time | Leases, expiry and every decision about money use the database's clock, not an instance's. Signature windows (5 minutes) and internal tokens (60 seconds, with 5 seconds of leeway) tolerate clock differences between machines. Time-ordered ids are for index locality. Nothing relies on a clock for their order: the one reader of that order, `ListEntries` by account, is [served by the ledger](04-system-design.md#3-how-an-entry-is-posted). |
| Reads from a standby | Before it uses a standby connection, an instance asks that standby how old its last replayed commit is. Over 5 seconds, it uses the primary. |
| Starting | An instance is ready only when its database is reachable and the schema version is at or above the lowest version its image needs. So old instances stay ready after the migration Job, and a rollback works. |
| Stopping | On a stop signal an instance fails its readiness check, takes no new work, finishes requests in flight and the message in hand, commits offsets, gives up its locks and closes its pools, within 25 seconds. A statement load in progress is abandoned and rolled back, and starts again later. |

- **Why the database, not a coordinator.** The locks sit next to the data they guard, so a lock and the data fail
  together. There is no second system that can disagree with the first. It works the same on Compose and Kubernetes.
- **"Committed means durable" is an assumption every other rule leans on:** the outbox (events saved with the change,
  then sent), the inbox with offsets committed after the transaction, and the sagas (processes made of local
  transactions). Synchronous replication is what keeps it true when one server is lost, under the conditions in
  [what a commit guarantees](#74-what-a-commit-guarantees).

### 7.3 Calls between services

| Rule | Value |
|---|---|
| Deadline | `edge-api` gives every request 3 seconds. The deadline travels with each gRPC call. A service refuses work whose deadline has passed. A deadline never cancels a commit in progress. |
| Retry | A call is retried at one place only: by `edge-api`, the first caller. It tries once more, only on "unavailable", with jitter (a random wait). This is safe because every command carries its key. `payments` does not retry its call to `ledger` inside a request: the claim recovery scheduler finishes an interrupted saga step. |
| Retry budget | In any 10 seconds, a client may retry at most 10 percent of its calls or 3 calls, whichever is greater. |
| Load balancing | gRPC keeps one long connection, so a plain Kubernetes Service would send all calls to one instance. Internal Services are headless (the name resolves to every instance) and clients balance round robin. A client resolves the name again when a connection closes, and waits at most 2 seconds before reconnecting. A server ends a connection after 5 minutes at most, which also spreads load. This limit holds from milestone 3a, for `ledger` and `payments`. |
| Rolling update | A new instance counts as available only after a minimum ready time (15 seconds, an estimate). How quickly a client sees a new address is unverified: milestone 5 measures it and sets the minimum ready time above it. The target "no failed request during a rolling update" is counted at the edge, by a client that does not retry. Internal calls may use their one retry. |
| Shedding | Each instance caps its requests in flight. Above the cap it answers with a status that is not retried: `RESOURCE_EXHAUSTED` in gRPC, and 503 `OVERLOADED` with `Retry-After` at the public API. Waiting for a database connection is capped at 250 ms. The cap on requests in flight holds from milestone 3a. In milestone 2 `ledger` has only the 250 ms. |
| The bank | Connect within 1 second, answer within 5. A circuit breaker (it stops calling for a while after repeated failures) opens after 5 failures in a row for 30 seconds. |

### 7.4 What a commit guarantees

Each cluster replicates synchronously: method `any`, number 1, data durability `required`
([ADR-0019](adr/0019-postgresql-replication-failover-and-scaling.md)).

**The guarantee: a commit that Atlas acknowledged is on two servers.** It survives the loss of any one server. The
conditions: one server is lost at a time, and the commit's wait was not cut short.

PostgreSQL writes a commit to the primary's disk before it waits for the standby. So a commit that was **not**
acknowledged may or may not survive. Its outcome is unknown to the caller, who repeats with the same key.

Three rules:

1. **Atlas never cuts a commit short.** No statement timeout applies to `COMMIT`: the session sets it to zero first. A
   request deadline does not cancel a commit in progress. A broken connection or a warning at `COMMIT` is an unknown
   outcome, never success and never refusal.
2. **"Already done" is said only after the standby has it.** A repeat of `PostEntry` that finds its key in
   `entry_answers` first makes a small write (`entry_answers.confirmed_at`) and commits. That commit waits for a
   standby, which by then holds everything before it. Only then does the ledger answer. Every service does the same
   before it answers a repeat from a command row or the command log (`confirmed_at`). The outbox relay marks a batch
   as taken and commits before it publishes, so no event leaves from a row that only the primary holds.
3. **Work that leaves Atlas starts from a replicated row.** A bank send, an enquiry and a webhook attempt each take
   their row by writing a lease and committing. That commit is the same barrier.

A primary cut off from its standbys cannot acknowledge a commit. Whether a wait that is cancelled returns success with a
warning is unverified; the three rules do not depend on it. Milestone 5 tests it.

Failover targets depend on what is lost:

- The primary's pod is killed: writes resume within 60 seconds (the target).
- The primary's node is lost: measured and reported in milestone 5, with no target. Kubernetes must first notice the
  node, and how the operator handles a primary on an unreachable node is unverified.

### 7.5 Timeouts that bound a silent failure

An instance can vanish without closing its connections. These timeouts bound what it can hold. The values are design
values that milestone 5 tunes.

| Where | Setting | Value |
|---|---|---|
| PostgreSQL, service roles | Idle in a transaction | 10 s, then the session is ended and its locks are freed |
| PostgreSQL, service roles | Waiting for a lock | 2 s |
| PostgreSQL, request paths | One statement | 5 s. None for the statement load and for migrations, which set their own. Never on `COMMIT` |
| PostgreSQL, server side | TCP keepalive | idle 5 s, interval 2 s, 3 probes; unacknowledged data 10 s |
| Clients | Connect | 2 s |
| Clients | Socket read | 10 s |
| Connection pools | Lifetime, checks | 5 minutes at most; checked before use after 5 s idle; a connection that reports "read-only transaction" or any connection error is dropped |
| Migrations | Waiting for a lock | 5 s, then the Job retries |

- With these, a lock or a leader lock held by an instance that vanished is freed in about 15 seconds (an estimate).
- A drill will cut an instance off from the network in the middle of a posting.
