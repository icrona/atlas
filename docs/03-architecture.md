# Architecture

What are the pieces of Atlas, why does each exist, who calls whom and how, and what does a core service look like
inside? The words used here are defined in [the domain model](02-domain-model.md).

The views go from the outside in: context, containers, then components. A *container* here means a separately running
program or data store, not only a Docker container.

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
| `edge-api` | Go | Tenancy and Access | PostgreSQL database `edge`: marketplaces, sellers, API keys, console roles. Key-value store (DynamoDB): idempotency records and rate-limit counters. | The one public entry point: authentication, tenancy, the public API |
| `payments` | Java 25, Spring Boot | Payments | PostgreSQL database `payments` | The life of payments, refunds and payouts. Talks to the bank. |
| `ledger` | Java 25, Spring Boot | Ledger | PostgreSQL database `ledger` | Records every movement of money and guards the balances |
| `recon` | Go | Reconciliation | PostgreSQL database `recon`. Reads statement files from object storage (S3) through a queue (SQS). | Compares the ledger with the bank's statement |
| `webhook-dispatcher` | Go | Notifications | PostgreSQL database `webhooks`. Reads signing secrets from Secrets Manager. | Delivers webhooks to servers Atlas does not control |
| Kafka | Apache Kafka, KRaft mode (no ZooKeeper), one broker locally | none | Topics | Carries events between services |
| Identity provider | Dex, a small OpenID Connect (login protocol) provider with static demo users | none | Console logins | Logs console users in |
| Telemetry | OpenTelemetry Collector, Prometheus, Loki, Tempo, Grafana | none | Traces, metrics, logs | Shows what the system is doing |
| Cloud services | LocalStack (a local emulator of AWS): S3, SQS, KMS, Secrets Manager, DynamoDB, created by Terraform | none | Its own objects, queues, keys and records | Files, queues, encryption keys, secrets, key-value data |
| `bank-sim` | Go, in `sim/bank-sim`, outside `services/` | Bank (external) | Its own state | Stands in for the bank and the buyers |

No service reads another service's database.

### 2.2 Request path

These are the synchronous calls. The caller waits for an answer.

```mermaid
flowchart TB
    CON["Console"]
    DEX["Identity provider<br/>Dex"]
    MKT["Marketplace backend<br/>external"]
    BANK["bank-sim<br/>external bank"]

    EDGE["edge-api<br/>Go"]
    PAY["payments<br/>Java"]
    LED["ledger<br/>Java"]
    REC["recon<br/>Go"]
    HOOK["webhook-dispatcher<br/>Go"]

    CON -->|"log in: OpenID Connect"| DEX
    CON -->|"REST"| EDGE
    MKT -->|"REST, signed"| EDGE
    BANK -->|"REST, signed"| EDGE
    EDGE -->|"gRPC: commands, queries"| PAY
    EDGE -->|"gRPC: queries only"| LED
    EDGE -->|"gRPC"| REC
    EDGE -->|"gRPC"| HOOK
    PAY -->|"gRPC: OpenAccount, PostEntry"| LED
    PAY -->|"REST: transfer, enquiry"| BANK
    REC -->|"gRPC: PostEntry"| LED
    REC -->|"gRPC: replay bank facts"| PAY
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
    PAY -->|"bank API credentials"| SM
    EDGE -->|"bank signing secret"| SM
    EDGE -->|"idempotency, rate limits"| DDB
```

- `webhook-dispatcher` creates an endpoint's signing secret in Secrets Manager when the endpoint is registered, returns
  it once, and reads it when sending.
- `payments` reads its credentials for the bank API from Secrets Manager. `edge-api` reads the secret that verifies
  the bank's signed calls.
- Every service sends its traces, metrics and logs to the OpenTelemetry Collector over OTLP, the OpenTelemetry
  protocol. The pipeline is in [the operations view](05-operations-view.md).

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
| `edge-api` | `payments` | gRPC | Commands and queries |
| `edge-api` | `ledger` | gRPC | Queries only: balances, entries, trial balance |
| `edge-api` | `recon` | gRPC | Breaks and their resolution |
| `edge-api` | `webhook-dispatcher` | gRPC | Endpoints, deliveries, replay |
| `payments` | `ledger` | gRPC `PostEntry` and `OpenAccount`, with an idempotency key | Move money, open wallets |
| `payments` | Bank | REST with an idempotency key | Send a transfer, enquire about a transfer |
| `payments` | KMS | Cloud API | Envelope encryption of the payout destination's account number |
| `recon` | `ledger` | gRPC `PostEntry` | Adjustments an operator has approved |
| `recon` | `payments` | gRPC `IngestBankCredit`, `IngestTransferStatus` | Replay a bank fact the notification path missed |
| `webhook-dispatcher` | Marketplace backend | Signed HTTPS POST | Webhooks |

*Envelope encryption*: the data is encrypted with a data key, and the data key is encrypted by a key that stays in KMS.

`edge-api` never changes the ledger. Only `payments` and `recon` post entries.

Internal calls that start from a request carry a short-lived signed token from `edge-api` that names the tenant and
the actor. Work that starts from a scheduler or an event carries a service token instead: it names the calling service
and the marketplace the work is for. See [ADR-0014](adr/0014-identity-tenancy-and-isolation.md).

### 3.3 Events

| Topic | Published by | Consumed by |
|---|---|---|
| `ledger.entries.v1` | `ledger` | `recon` |
| `payments.events.v1` | `payments` | `webhook-dispatcher`, `edge-api` |
| `recon.events.v1` | `recon` | `edge-api` |

`edge-api` consumes events only to fill the operator attention queue. Topics, keys and failure handling are in
[the system design](04-system-design.md).

### 3.4 Files

`bank-sim` writes the daily statement file to S3. S3 notifies an SQS queue. `recon` reads the queue, then the file.

### 3.5 Two cases worth knowing early

- **Seller onboarding is synchronous.** `edge-api` creates the seller, then calls `payments.RegisterSeller`. That
  calls `ledger.OpenAccount` twice (pending, available) and stores the seller's wallet: the two account ids. Each step
  is idempotent (safe to repeat), so a retry heals a half-finished onboarding.
- **Creating a payment makes no bank call.** Atlas assigns virtual account numbers itself, from a prefix it owns.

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
    GRPC["Inbound gRPC<br/>PostEntry, OpenAccount,<br/>GetBalance, ListEntries, TrialBalance"]
    RELAY["Scheduler<br/>outbox relay"]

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
    GRPC["Inbound gRPC<br/>RegisterSeller, CreatePayment,<br/>ReleasePayment, RefundPayment,<br/>CreatePayout, IngestBankCredit,<br/>IngestTransferStatus, AssignBankCredit, queries"]
    SCH["Schedulers<br/>payment expiry, bank instruction sender,<br/>unknown-outcome enquiry, outbox relay"]

    subgraph CORE["Core: no technology"]
        UC["Application<br/>use cases and outbound ports"]
        DOM["Domain<br/>Payment, Payout, Refund, BankCredit,<br/>FeeRule, SellerWallet,<br/>PayoutDestination, Money"]
    end

    PGA["PostgreSQL adapter"]
    LEDA["Ledger client"]
    BANKA["Bank client<br/>anti-corruption layer"]
    KMSA["KMS adapter"]
    KA["Kafka adapter"]

    PG[("Database payments")]
    LED["ledger service"]
    BANK["Bank"]
    KMS["KMS"]
    KAFKA[["Kafka"]]

    GRPC --> UC
    SCH --> UC
    UC --> DOM
    UC --> PGA
    UC --> LEDA
    UC --> BANKA
    UC --> KMSA
    UC --> KA
    PGA --> PG
    LEDA --> LED
    BANKA --> BANK
    KMSA --> KMS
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
| `adapter.out.postgres`, `adapter.out.kafka`, `adapter.out.ledger`, `adapter.out.bank`, `adapter.out.kms` | What the service calls out to |
| `config` | Wiring only |

ArchUnit tests (architecture rules written as tests) enforce this and fail the build.

Go services (`edge-api`, `recon`, `webhook-dispatcher`):

| Path | Holds |
|---|---|
| `internal/domain` | Domain code. Standard library imports only. |
| `internal/app` | Use cases and port interfaces |
| `internal/adapter/...` | `http`, `grpc`, `kafka`, `postgres`, `s3`, `sqs`, `secrets`, `dynamodb` |
| `cmd/<service>/main.go` | Wiring |

An import-boundary rule in the Go linter enforces this and fails the build.

### 4.5 Proportion

| Program | How much structure | Why |
|---|---|---|
| `ledger`, `payments` | Full tactical domain-driven design: aggregates, repositories as ports, domain events | The rules about money live here |
| `edge-api`, `recon`, `webhook-dispatcher` | Ports and adapters with plain structs, no ceremony | The hard part is moving data between systems |
| `bank-sim` | A simple layered program, no hexagon | It is a test double, not part of Atlas |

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
| Bank | External | `bank-sim` | Its own state | Bank API and statement file |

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
