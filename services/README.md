# Services

The backend services, one folder per bounded context. The split is in `docs/adr/`.

| Folder | Language | What it does today |
|---|---|---|
| [`ledger/`](ledger/README.md) | Java | Answers `GetBalance` over gRPC |

The Gradle build for the Java services is rooted at the repository root, so that it can read `contracts/`.
