# Infrastructure

| Folder | Holds | State |
|---|---|---|
| [`compose/`](compose/README.md) | The Compose stack for one machine and for CI | PostgreSQL, `ledger`, `edge-api` and telemetry |
| [`observability/`](observability/README.md) | Collector, Tempo, Prometheus, Loki and Grafana configuration | Data sources, no dashboards or alerts |

Not built yet:

- Terraform for LocalStack, under `terraform/`.
- The Helm charts for the reference topology, under `helm/`.
- The identity provider's realm file: its users, clients and rules, with no credentials in it.
