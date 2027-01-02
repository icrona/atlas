# Infrastructure

| Folder | Holds | State |
|---|---|---|
| [`compose/`](compose/README.md) | The Compose stack for one machine and for CI | PostgreSQL, `ledger` and `edge-api` |

Not built yet:

- Telemetry configuration, under `observability/`.
- Terraform for LocalStack, under `terraform/`.
- The Helm charts for the reference topology, under `helm/`.
- The identity provider's realm file: its users, clients and rules, with no credentials in it.
