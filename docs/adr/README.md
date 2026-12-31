# Architecture decision records

Which decisions shape Atlas, and where is each one explained? One file per decision. The format and the rules are in
[ADR-0001](0001-record-architecture-decisions.md).

| ADR | Title | Decision |
|---|---|---|
| 0001 | [Record architecture decisions](0001-record-architecture-decisions.md) | Numbered ADRs in `docs/adr/`; a later ADR supersedes an earlier one. |
| 0002 | [Build a marketplace wallet](0002-build-a-marketplace-wallet.md) | Build a wallet and payout platform for marketplaces. |
| 0003 | [One service per bounded context](0003-one-service-per-bounded-context.md) | Five services, one per context, with the simulated bank outside. |
| 0004 | [Java for the money core, Go for the edge](0004-java-for-the-money-core-go-for-the-edge.md) | Java 25 for `ledger` and `payments`; Go for the rest. |
| 0005 | [One public monorepo](0005-one-public-monorepo.md) | One repository for code, contracts, infrastructure and documents. |
| 0006 | [Money as integer minor units](0006-money-as-integer-minor-units.md) | A whole number of minor units plus a currency code; no floating point. |
| 0007 | [Double-entry ledger with stored balances](0007-double-entry-ledger-with-stored-balances.md) | Append-only journal; balances updated in the same transaction as the entry. |
| 0008 | [Consistency without distributed transactions](0008-consistency-without-distributed-transactions.md) | Idempotency, outbox, inbox and sagas instead of two-phase commit. |
| 0009 | [Kafka and protobuf for events](0009-kafka-and-protobuf-for-events.md) | Domain events on Kafka, with protobuf schemas in `contracts/`. |
| 0010 | [Hexagonal architecture enforced in CI](0010-hexagonal-architecture-enforced-in-ci.md) | Adapters, application, domain; the build fails on a broken boundary. |
| 0011 | [PostgreSQL per service](0011-postgresql-per-service.md) | One database and one role per service; SQL-first, no object-relational mapper. |
| 0012 | [Unknown bank outcomes are a state](0012-unknown-bank-outcomes-are-a-state.md) | A timeout leads to `UNKNOWN`, resolved by enquiry under the same key. |
| 0013 | [Cloud edges on LocalStack with Terraform](0013-cloud-edges-on-localstack-with-terraform.md) | AWS-style services emulated by LocalStack and created by Terraform. |
| 0014 | [Identity, tenancy and isolation](0014-identity-tenancy-and-isolation.md) | Signed requests, OpenID Connect, and the tenant taken only from a signed token. |
| 0015 | [Observability with OpenTelemetry and Grafana](0015-observability-with-opentelemetry-and-grafana.md) | OpenTelemetry for signals; Prometheus, Loki, Tempo and Grafana to view them. |
| 0016 | [Delivery with GitHub Actions, Compose and kind](0016-delivery-with-github-actions-compose-and-kind.md) | Trunk-based pipeline; Compose to run, kind to prove the Kubernetes deployment. |
| 0017 | [Testing strategy and the invariant checker](0017-testing-strategy-and-the-invariant-checker.md) | Layered tests plus an independent checker that shares no service code. |
| 0018 | [Console as a React single-page app](0018-console-as-a-react-single-page-app.md) | A static React app that talks only to `edge-api`. |
