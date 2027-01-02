# Infrastructure

| Folder | Holds | State |
|---|---|---|
| [`compose/`](compose/README.md) | The Compose stack for one machine and for CI | PostgreSQL, `ledger`, `edge-api`, the console, telemetry and LocalStack |
| [`observability/`](observability/README.md) | Collector, Tempo, Prometheus, Loki and Grafana configuration | Data sources, no dashboards or alerts |
| [`terraform/`](terraform/README.md) | The cloud resources, applied to LocalStack | Statements bucket and queues, KMS keys, one secret |

Not built yet:

- The Helm charts for the reference topology, under `helm/` (milestone 5).
- The identity provider's realm file: its users, clients and rules, with no credentials in it (milestone 3).
