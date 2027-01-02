# Services

The backend services, one folder per bounded context. The split is in `docs/adr/`.

| Folder | Language | What it does today |
|---|---|---|
| [`edge-api/`](edge-api/README.md) | Go | Serves one development route that reads a balance from `ledger` |
| [`ledger/`](ledger/README.md) | Java | Records money: accounts, journal entries and balances, over gRPC |
| [`payments/`](payments/README.md) | Java | Registers marketplaces and sellers. Payments themselves are being built. |

The Gradle build for the Java services is rooted at the repository root, so that it can read `contracts/`.
