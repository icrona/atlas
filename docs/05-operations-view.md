# Operations view

How is Atlas watched, built, released and run? This page covers observability (what the system reports about itself)
and delivery. The decisions are in [ADR-0015](adr/0015-observability-with-opentelemetry-and-grafana.md) and
[ADR-0016](adr/0016-delivery-with-github-actions-compose-and-kind.md).

## 1. Observability pipeline

```mermaid
flowchart LR
    SVC["Services and bank-sim<br/>OpenTelemetry SDK or agent"]
    COL["OpenTelemetry Collector"]
    TEMPO["Tempo<br/>traces"]
    PROM["Prometheus<br/>metrics"]
    LOKI["Loki<br/>logs"]
    GRAF["Grafana<br/>dashboards and alert rules"]
    SINK["Local webhook sink"]
    RUN["Runbooks in ops/"]

    SVC -->|"OTLP"| COL
    COL --> TEMPO
    COL --> PROM
    COL --> LOKI
    TEMPO --> GRAF
    PROM --> GRAF
    LOKI --> GRAF
    GRAF -->|"alert"| SINK
    GRAF -.->|"each alert links to one"| RUN
```

OTLP is the OpenTelemetry protocol for sending telemetry. Dashboards, alert rules and the Collector configuration are
code in `infra/observability/`.

## 2. What is measured

### Traces

- W3C trace context travels in REST, gRPC and Kafka headers.
- The trace context is stored with the outbox row, so a trace continues across the asynchronous hop.
- Business identifiers (payment id, payout id) are span attributes.

### Metrics

| Group | Metrics |
|---|---|
| Every endpoint | Request rate, errors, duration |
| Runtime and plumbing | Runtime metrics, Kafka consumer lag, outbox age, database pool |
| Payments and payouts | Payments by state, payouts by state, age of the oldest `UNKNOWN` payout |
| Money checks | Open breaks, `SUSPENSE` balance, trial-balance difference (must always be zero) |
| Webhooks | Success rate, delivery delay |

### Logs

- Structured JSON, with trace id and marketplace id.
- No personal data. Account numbers are masked.

## 3. Service-level objectives

A service-level objective is a target the service is measured against over time.

| Objective | Target |
|---|---|
| Create-payment availability | 99.9 % |
| Create-payment latency | 99th percentile under 300 ms ([targets](01-scope.md#targets)) |
| Bank notification to money held | 99 % under 1 second |
| First webhook attempt | 99 % under 5 seconds |
| Correctness | Trial-balance difference equal to zero at all times |

Alerts use multi-window burn rates: they fire when the error budget is being spent too fast, checked over a short and
a long window. Each alert links to a runbook in `ops/`.

## 4. Delivery pipeline

Development is trunk-based. All work lands through pull requests with required checks.

```mermaid
flowchart TB
    PR["Pull request"]
    CHK["Required checks<br/>filtered by changed paths"]
    MAIN["Merge to main"]
    IMG["Build images, tag with commit"]
    REG["GitHub Container Registry"]
    NIGHT["Nightly run"]
    TAG["Version tag"]
    REL["Versioned images, SBOM,<br/>provenance, GitHub Release"]
    PAGES["GitHub Pages<br/>documents and reports"]

    PR --> CHK
    CHK --> MAIN
    MAIN --> IMG
    IMG --> REG
    MAIN --> NIGHT
    MAIN --> TAG
    TAG --> REL
    REL --> REG
    MAIN --> PAGES
```

SBOM means software bill of materials: the list of what is inside an image.

| Stage | What runs |
|---|---|
| Pull request | Java build, unit and integration tests (Testcontainers) |
| | Go build, tests and lint |
| | Web build and tests |
| | Contract lint and breaking-change check |
| | Terraform format, validate and policy scan |
| | End-to-end smoke on Docker Compose |
| | Code scanning and dependency review |
| Merge to `main` | Build images and push them to the registry, tagged with the commit |
| Nightly | Full end-to-end suite, Terraform apply against LocalStack, Helm deploy to a kind cluster, short load test, [invariant checker](adr/0017-testing-strategy-and-the-invariant-checker.md) |
| Version tag | Images tagged with the version, SBOM, build provenance attestation, GitHub Release with notes |

- There is one version number for the whole repository.
- GitHub Pages publishes the documents and the latest test, coverage and end-to-end reports.

### Database changes

Schema changes follow expand, migrate, contract, each in its own release:

- **Expand:** add the new shape beside the old one.
- **Migrate:** move data and code to the new shape.
- **Contract:** remove the old shape.

A service must run against the schema before and after each step.

## 5. Environments

| Environment | What it is |
|---|---|
| `local` | Docker Compose on a laptop |
| `ci` | Docker Compose on a CI runner |
| `kind` | Kubernetes in Docker, inside CI, optionally local |

Nothing is hosted permanently.

## 6. Compose profiles

| Profile | Starts |
|---|---|
| `core` | PostgreSQL, Kafka, LocalStack with its Terraform apply, the five services, `bank-sim`, Dex |
| `ui` | The console |
| `obs` | The telemetry stack |

LocalStack is in `core` because the services cannot run their journeys without it: `payments` needs KMS, `recon` needs
S3 and SQS, `webhook-dispatcher` needs Secrets Manager.

## 7. Memory budget

The budget is a 6 GB Docker limit. These are estimates, to be measured in milestone 1.

| Component | Estimate |
|---|---|
| PostgreSQL | 300 MB |
| Kafka | 800 MB |
| `ledger` | 450 MB |
| `payments` | 450 MB |
| Four Go programs, about 50 MB each | 200 MB |
| LocalStack | 700 MB |
| Telemetry | about 1,000 MB |
| Dex and the console | about 80 MB |
| **Total** | **about 4 GB** |

## 8. Kubernetes layout

One kind cluster, with one umbrella Helm chart in `infra/helm/atlas` and a sub-chart per service.

| Namespace | Holds |
|---|---|
| `atlas` | The Atlas workloads |
| `data` | PostgreSQL and Kafka |
| `observability` | The telemetry stack |

Ingress leads to `edge-api` and the console.
